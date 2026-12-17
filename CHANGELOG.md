# Changelog
All notable changes to RespawnNpc are documented here.  
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/);  
versioning follows [SemVer](https://semver.org/).

## [1.1.0] - 2026-12-17
### Added
- Guard combat driven by `NpcAlertChangeEvent` (`cancelMoveTo`, unlock; calm resumes walk).
### Changed
- Return-to-post: single 0.5 s arrive poll while watches exist; face, lock, snap at post.
- Snapshot apply deferred one tick after spawn so clients keep clothes/weapon.
- Failed apply / manual spawn retry persists `next_respawn` before the 30 s timer.
- Plugin enable/disable shares `tearDown` (unregister command listener, clear services, close DB).
- Guard uses `RespawnService` RAM lookups; `/make-guard` no longer loads full snapshot rows.
### Removed
- Proximity combat bands and always-on return tick.
- Unused `SqliteSchema` helper (tables still via `CREATE TABLE IF NOT EXISTS`).

## [1.0.2] - 2026-12-16
### Changed
- Target Plugin API raised to **0.9.4.5**.

## [1.0.1] - 2026-12-16
### Changed
- Target Plugin API raised to **0.9.4**; build targets Java **25**.
- `/respawn-update` modes consolidated into one service write path (snapshot/pose flags).
- Chat for `/respawn-info` and `/respawn-list` formatted via `RespawnFormat`.
- Safer body replace on `/respawn-now` / respawn due (unbind before delete).
- Guard combat / `isAlerted` and moveTo precision tightened.
- README / AGENTS docs cleaned up; repo links use `mahagst`.

## [1.0.0] - 2026-09-18
### Changed
- Respawn timers and `next_respawn` use **world time** (pause / empty idle do not advance due).
- Legacy unix `next_respawn` values migrate to world time on startup.
- Failed or overdue spawns retry every **30 s**; default bodies from failed spawns are cleaned up.
- Pending / retry state reporting clarified in commands.

## [0.9.3] - 2026-09-17
### Added
- `/respawn-list timer` -- active guard ticks and covered respawn ids.
- Combat proximity bands (idle / medium / fast) based on player distance to post/NPC.
### Changed
- Guard stack rebuilt again: `GuardFeature` replaced by `GuardService` + `Pose`.
- Return-to-post after leaving; proximity bands dropped when a death timer arms.
- `abortEnable` unwinds services and DB if load fails.
- `moveTo` re-issue while walking; combat state feedback in list/info.

## [0.8.7] - 2026-09-16
### Added
- Optional guard posts: `/make-guard` / `/guard-remove` (walk, arrive, lock facing).
- `RespawnService` owns register / death / spawn; plugin stays commands + lifecycle.
- Per-world SQLite (`<WorldName>.db`); spawn/guard yaw stored as degrees.
### Changed
- Guard phases (waiting / walking / combat) on a shared tick model.
- Settle delay before walk; stuck checks / force-replace paths for living bodies.
- Alert polling unlocks idle guards into combat watch when `isAlerted`.

## [0.7.3] - 2026-09-15
### Added
- First tagged release: register NPC snapshot + admin spawn pose; death -> timer -> spawn.
- Commands: `/make-respawn`, `/respawn-update` (snapshot / pose / all / timer),  
  `/respawn-now`, `/respawn-remove`, `/respawn-info`, `/respawn-list`.
- `SqliteSchema.ensureColumn` for schema evolution.
- Optional `#id` targeting for several commands.

[1.1.0]: https://github.com/mahagst/rw-respawn-npc/compare/v1.0.2...v1.1.0
[1.0.2]: https://github.com/mahagst/rw-respawn-npc/compare/v1.0.1...v1.0.2
[1.0.1]: https://github.com/mahagst/rw-respawn-npc/compare/v1.0.0...v1.0.1
[1.0.0]: https://github.com/mahagst/rw-respawn-npc/compare/v0.9.3...v1.0.0
[0.9.3]: https://github.com/mahagst/rw-respawn-npc/compare/v0.8.7...v0.9.3
[0.8.7]: https://github.com/mahagst/rw-respawn-npc/compare/v0.7.3...v0.8.7
[0.7.3]: https://github.com/mahagst/rw-respawn-npc/releases/tag/v0.7.3
