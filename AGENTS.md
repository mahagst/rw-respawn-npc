# rw-respawn-npc - NPC respawn + optional guard
Rising World server plugin (Unity API **0.9.4.5**): register NPC with snapshot +  
spawn pose; after death a one-shot timer respawns it. Optional guard post:  
`moveTo` after spawn; combat via `NpcAlertChangeEvent`.

See root [`AGENTS.md`](../AGENTS.md) for chat language, Javadoc, and disable rules.

## Architecture
```text
RespawnNpcPlugin   -- lifecycle, admin, commands, LoS/#id focus
RespawnService     -- timers, death -> schedule, spawn/apply; update flags
RespawnFormat      -- info/list chat lines
guard/             -- GuardService (Listener) + GuardPost (RAM)
RespawnRepository  -- SQLite: respawn_npcs + guard_posts
NpcSnapshot        -- capture / apply settable fields
Pose               -- lookYaw / faceYaw (respawn must not import guard)
SqliteSchema       -- ensureColumn
```

Enable: open world db -> schema -> services -> `setGuardHooks` ->  
`loadMaps` / `loadPosts` -> `start` / `startWalks` -> command listener.  
Load failure: `abortEnable()` (no timers/walks). No second plugin / guard.db.

## Flow
```text
1. Admin at spawn pose; LoS or nearest NPC within 10; /make-respawn 60
2. Store respawn_id + npc id + spawn pose + snapshot + interval
3. Optional /make-guard <id> at watch post
4. NpcDeathEvent -> next_respawn = world time + interval; one-shot Timer
5. Timer -> re-check world time -> spawn + apply + rebind
6. Guard return-to-post: at post -> turn and lock;
   else moveTo and poll position until arrival.
7. NpcAlertChangeEvent: alerted -> combat (cancelMoveTo, unlock);
   None -> leave combat -> resume return-to-post
```

Death never overwrites the snapshot.

## Commands
Admins only. Ignore silently otherwise (do not cancel). Auto-respawn silent.  
Command failures -> chat to that admin; runtime failures -> `System.out` only.  
No name clash with RespawnChest (`/make-refill`, `/refill-*`).

| Command                           | Effect                                        |
| --------------------------------- | --------------------------------------------- |
| `/make-respawn <minutes>`         | Register; already registered = error          |
| `/respawn-update`                 | Snapshot only (`snapshot` = same)             |
| `/respawn-update pose`            | Spawn pose only (not guard)                   |
| `/respawn-update all`             | Snapshot + pose (one SQL write)               |
| `/respawn-update timer <minutes>` | Interval only (pending not restarted)         |
| `/respawn-update #id ...`         | Same modes by id (`#` required)               |
| `/respawn-now [#id]`              | Spawn now; delete live body after success     |
| `/respawn-remove [#id]`           | Drop row + timer + guard; NPC stays           |
| `/respawn-info [#id]`             | Interval, pending/retry, positions            |
| `/respawn-list`                   | All entries; see pending / retry / due labels |
| `/respawn-list timer`             | Active guard ticks + covered ids              |
| `/make-guard <id>`                | Post = your xyz + yaw; walk + lock            |
| `/guard-remove <id>`              | Clear post; NPC not moved                     |

Focus: LoS 10f, else nearest non-transient within 10. Optional `#id` / bare  
`id` for now/remove/info/guard; update id form is `#id` only.

Reject: transient; no focus (except list/id); missing minutes; already  
registered; bad update tokens; snapshot/`all` without living body; guard  
without living body.

Interval: `0` or less -> `MIN_TEST_SECONDS`; else cap at **86400** s.

**Not in scope:** loot tables, admin UI, always-on periodic respawn, corpse cleanup.

## API notes
- Spawn pose from admin (not NPC). DB yaw degrees; spawn uses `fromAngles(0, yaw, 0)`.
- Spawn: `World.spawnNpc(..., false)` (persistent).
- Apply setters only; secondary item + pregnant capture-only.
- Clothes serialize; skin null-safe for animals; equipped with Modifier.
- Behaviour / attack reaction: `set*` if overridden, else `reset*`.
- `/respawn-now`: unbind old npc id from RAM **before** `delete()`.
- Timer work bound to generation (respawn) or Watch identity (guard).

```text
NpcDeathEvent
  -> map miss / already pending: return
  -> next_respawn = getIngameTimestamp() + interval (abort if DB write fails)
  -> one-shot Timer; onPending -> guard drops combat + watch
  -> onRespawnDue: re-check world time, spawn + apply + complete + rebind
  -> spawn/DB fail: delete default body if any; scheduleRetry 30s
```

At most one pending Timer per `respawn_id`. Startup migrates legacy unix  
`next_respawn`, resumes timers (overdue -> 30 s retry). Never spawn overdue  
bodies synchronously in `start`. Do not spawn missing idle bodies  
(`getNpc == null` may mean unloaded).

### Guard runtime (RAM only)
Status: `combat` / `walking` / `at post` (list may show `away` if off-post  
without a watch -- no auto-resume). Combat and pending skip walk.

Arrival polls are active only while guard watches exist. The far poll checks
due walks every 2 s; within 1 world unit (XZ), the near poll also checks every
0.25 s. Within 0.1 units, start the turn and lock. If still outside that
threshold 30 s of wall-clock time after `moveTo`, reissue it. Polls skip guards
that are turning or in combat.

Combat (event only):
- `NpcAlertChangeEvent` != `None` -> `enterCombat` (`cancelMoveTo`, unlock, drop watch)
- `None` -> `leaveCombat` (at post -> turn/lock; else walk now)
- `onBodyReplaced` -> settle+walk if post exists; `onPending` clears combat/watch

Startup: at post -> turn and lock; off-post -> walk; pending/missing skipped.

## Persistence: SQLite
One file per world. `foreign_keys=ON`, `journal_mode=DELETE`. Close on disable  
(no WAL checkpoint).

RAM: `npcIdToRespawnId`, `byRespawnId` (`RespawnState`). Guard posts + watches  
- combat set in `GuardService`. Death filter uses RAM (no full-row DB).  
DB writes only on enable load / make / remove / updates. Writes return false on  
SQL failure; RAM/chat only after success.

```text
respawn_npcs:
  respawn_id PK AUTOINCREMENT,
  current_npc_id, type_id, variant, type_name,
  pos_x/y/z, yaw,                  -- spawn pose (admin)
  interval_seconds, next_respawn, created_at,
  -- snapshot fields (see NpcSnapshot); sec_* + pregnant capture-only

guard_posts:
  respawn_id PK FK -> respawn_npcs ON DELETE CASCADE,
  pos_x/y/z, yaw                   -- independent of spawn pose
```

Schema evolution: `CREATE TABLE IF NOT EXISTS` + permanent `ensureColumn`.  
Template: [`_tools/templates/SqliteSchema.java`](../_tools/templates/SqliteSchema.java).

## Build
Java **25**. JAR `RespawnNpc` -> `plugins/RespawnNpc/`.  
`plugin.yml` at `resources/plugin.yml` in the JAR.

```powershell
.\_tools\bootstrap-libs.ps1 -P rw-respawn-npc
cd rw-respawn-npc; mvn -B package
```

## Agent notes
- Package: `de.mahagst.risingworld.respawnnpc` (+ `.guard`)
- `respawn_id` is identity; NPC global id is the current body only
- Capture never on death; death hot path = RAM map first
- Spawn pose != guard post; `/respawn-update pose` never changes guard
- `notes.md` / `ideas.md` = scratch; this file is the spec
