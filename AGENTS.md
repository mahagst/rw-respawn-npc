# rw-respawn-npc - NPC respawn + optional guard
Rising World server plugin (Unity API **0.9.4.5**): register NPC with snapshot +  
spawn pose; after death a one-shot timer respawns it. Optional guard post:  
`moveTo` after spawn; combat via `NpcAlertChangeEvent`.

See root [`AGENTS.md`](../AGENTS.md) for chat language, Javadoc, and disable rules.

## Architecture
```text
RespawnNpcPlugin   -- lifecycle, admin, commands, LoS/#id focus
RespawnService     -- timers, death -> schedule, spawn/apply; update flags
RespawnFormat      -- info/list chat lines, coordinates and command failures
guard/             -- GuardService (Listener) + GuardPost (RAM)
RespawnRepository  -- SQLite: respawn_npcs + guard_posts
NpcSnapshot        -- capture / apply settable fields
Pose               -- lookYaw / faceYaw (respawn must not import guard)
```

Enable: open world db -> schema -> services -> `setGuardHooks` ->  
`loadMaps` / `loadPosts` -> `start(rows)` / `startWalks` -> command listener.  
Pass the rows from `loadMaps` directly to `start` after both loads succeed.  
Failed enable and disable share `tearDown()`: unregister listeners, stop timers,  
clear RAM and close SQLite. Ignore focus callbacks from a previous session.

## Flow
```text
1. Admin at spawn pose; LoS or nearest NPC within 10; /make-respawn 60
2. Store respawn_id + npc id + spawn pose + snapshot + interval
3. Optional /make-guard <id> at watch post
4. NpcDeathEvent -> next_respawn = world time + interval; one-shot Timer
5. Timer -> re-check world time -> spawn + rebind -> enqueue snapshot apply
6. Guard return-to-post: at post -> face + lock + snap;
   else moveTo and poll position until arrival.
7. NpcAlertChangeEvent: alerted -> combat (cancelMoveTo, unlock);
   None -> leave combat -> resume return-to-post
```

Death never overwrites the snapshot.

## Commands
Admins and `ALLOWED_UIDS` only. Ignore others silently (do not cancel).  
Auto-respawn is silent.  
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
| `/respawn-now [#id]`              | Delete live body first, then spawn now        |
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
- Timer generation invalidates work already queued when the timer was killed.
- Skip queued apply after removal, replacement, a new death timer or disable.

```text
NpcDeathEvent
  -> map miss / already pending: return
  -> next_respawn = getIngameTimestamp() + interval (abort if DB write fails)
  -> one-shot Timer; onPending -> guard drops combat + watch
  -> onRespawnDue: re-check world time, spawn + complete + rebind,
     then enqueue one tick: apply snapshot + onBodyReplaced
  -> pending read/spawn failure: keep due time, retry after 30 s
  -> failed manual spawn or deferred apply: persist next_respawn = world now,
     then retry after 30 s; log and do not start a new timer if the write fails
```

At most one pending Timer per `respawn_id`. Startup migrates legacy unix  
`next_respawn`, resumes timers (overdue -> 30 s retry). Never spawn overdue  
bodies synchronously in `start`. Do not spawn missing idle bodies  
(`getNpc == null` may mean unloaded).

### Guard runtime (RAM only)
Status: `combat` / `walking` / `at post` (list may show `away` if off-post  
without a watch -- no auto-resume). Combat and pending skip walk.

One arrive poll (0.5 s) runs only while walk watches exist. Within 0.5 world  
units (XZ): face post yaw, lock, snap. If still short 30 s after `moveTo`,  
reissue it. Combat skips the poll.

Combat (event only):
- `NpcAlertChangeEvent` != `None` -> `enterCombat` (`cancelMoveTo`, unlock, drop watch)
- `None` -> `leaveCombat` (at post -> lock; else walk now)
- `onBodyReplaced` -> settle+walk if post exists; `onPending` clears combat/watch

Startup: at post -> lock; off-post -> walk; pending/missing skipped.

## Persistence: SQLite
One file per world. `foreign_keys=ON`, `journal_mode=DELETE`. Close on disable  
(no WAL checkpoint).

`RespawnService` owns `npcIdToRespawnId` and `byRespawnId` (`RespawnState`).  
`GuardService` uses these RAM lookups for alerts and `/make-guard` without  
loading snapshot BLOBs. Guard posts, watches, combat and pending stay in guard RAM.  
Death events filter by body id in RAM before persisting the due time.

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

`createSchema` uses `CREATE TABLE IF NOT EXISTS`. For the first column migration,  
use [`_tools/templates/SqliteSchema.java`](../_tools/templates/SqliteSchema.java).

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
