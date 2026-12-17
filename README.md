# RespawnNpc - NPC respawn + optional guard
Server-side Rising World plugin: register an NPC as a quiet respawn point.  
Stand where it should return, target it, register once. After death a timer  
starts and a new copy spawns at **your** saved pose. Optional guard post: walk  
there after spawn; alert events pause the walk until calm. Players install  
nothing.

Not a perfect clone: every readable field is stored; only fields with setters  
are restored. Secondary hand + pregnancy are capture-only for later APIs.

| Item    | Value                               |
| ------- | ----------------------------------- |
| API     | Rising World Plugin API **0.9.4.5** |
| License | MIT -- [LICENSE](LICENSE)           |

## How it works
1. Stand at the respawn spot and face the desired direction.
2. Look at an NPC, or stand close if roaming (within 10 blocks).
3. Run `/make-respawn <minutes>`.
4. On death: one-shot timer (**world time** -- pause / empty idle do not count).
5. On due: spawn at **saved player pose**, then queue the snapshot for application.
6. Optional guard (`/make-guard`): lock at the post if already there;  
   otherwise walk back and poll position until arrival.  
   Alert events interrupt the walk; the guard resumes once calm.

Notes:
- Snapshot at register / `/respawn-update`, never on death.
- Spawn pose from admin position/rotation at register (or `pose` / `all`).
- Guard post independent; `/respawn-update pose` does not change it.
- Bare `/respawn-update` refreshes snapshot only.
- Further deaths do not restart a running timer.
- Respawn is silent; only the admin gets command chat.

## Commands
Admins (`Server_Admins`) and players listed in `ALLOWED_UIDS` only.  
Target NPC first (except list / `#id` forms);  
chat or `^` console **with** `/`.

| Command                           | Effect                                                    |
| --------------------------------- | --------------------------------------------------------- |
| `/make-respawn <minutes>`         | Register; snapshot + your pose. Already registered: error |
| `/respawn-update`                 | Snapshot only (`snapshot` token = same)                   |
| `/respawn-update pose`            | Spawn pose only (not guard)                               |
| `/respawn-update all`             | Snapshot + spawn pose                                     |
| `/respawn-update timer <minutes>` | Interval only                                             |
| `/respawn-update #2 ...`          | Same modes by respawn id                                  |
| `/respawn-now [#id]`              | Delete the live body first, then spawn its replacement    |
| `/respawn-remove [#id]`           | Unregister; living NPC stays                              |
| `/respawn-info [#id]`             | Interval, pending, spawn/current pos                      |
| `/respawn-list`                   | All registered NPCs                                       |
| `/respawn-list timer`             | Combat set + active walk watches                          |
| `/make-guard <id>`                | Guard post = your pose; walk + lock on arrive             |
| `/guard-remove <id>`              | Clear guard post                                          |

`#id` and bare `id` work for `now` / `remove` / `info` / guard.  
`/respawn-update` keeps the `#id` form.

Interval:
- Delay after death until respawn, in **world time**.
- `0` or less -> short test delay (plugin constant).
- Maximum: **24 hours** (`1440` minutes).

Rules:
- Transient NPCs cannot be registered.
- Target = LoS first, else nearest within 10 (unless `#id`).
- Respawn uses **saved** pose and snapshot, not death location.
- Snapshot update needs a living NPC; pose/timer work with `#id` if body missing.

## Install
```text
Plugins/RespawnNpc/RespawnNpc.jar
Plugins/RespawnNpc/<WorldName>.db
```

Pending due uses `Server.getIngameTimestamp`. Overdue pending on startup waits  
~30 s, then the normal timer path. Failed spawns and snapshot errors trigger  
a 30 s retry (`pending (retry)`) once the due time is saved. Missing idle bodies are not  
auto-spawned (may be unloaded). Legacy unix `next_respawn` converts once.

Agent/spec details: [AGENTS.md](AGENTS.md).
