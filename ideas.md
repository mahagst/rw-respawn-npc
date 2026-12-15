# Guard / plugin ideas
Open items only. Done work lives in code + [AGENTS.md](AGENTS.md).

## Open
- More NPC status labels for watchers (pending, walking, at post, stuck, ...)
- Combat arming uses player-to-post distance for medium. A guard fighting far  
  from its post never reaches the fast `isAlerted` check. Fine while spawn and  
  post stay close (no pathfinding). Later: use live NPC position for  
  walking/away guards.
- Chunk events to batch NPCs in one area instead of per-NPC polling.

## Discuss
- Generation timers: is `timer == null` + kill enough, or is generation still  
  needed against races after cancel?
- Merge `loadMaps` + `start` into one enable path if Guard load order allows.
- Split repository (RespawnRepo / GuardRepo) -- only if it pays for itself.

## Observations (keep short)
- `moveTo` uses better pathfinding, but alerted still prefers the move target  
  first -- alerted watcher still needed.
- Arrival after `moveTo` can be flaky (wander then collect); may be per-NPC.
- Locked-at-post NPCs still need the combat watcher to attack when alerted.
- With no nearby player, a walking NPC can teleport to post and lock correctly.
