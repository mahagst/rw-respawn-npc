# Guard / plugin ideas
Open items only. Done work lives in code + [AGENTS.md](AGENTS.md).

## Open
- More NPC status labels (pending, stuck, ...) if list/info needs them
- Chunk events to batch NPCs in one area instead of per-NPC arrive polls
## Discuss
- Generation timers: is `timer == null` + kill enough, or is generation still  
  needed against races after cancel?
- Merge `loadMaps` + `start` into one enable path if Guard load order allows.
- Split repository (RespawnRepo / GuardRepo) -- only if it pays for itself.
- Turn-step timers vs one-shot `setRotation` + lock (optics only)

## Done (keep out of Open)
- Combat via `NpcAlertChangeEvent` + `cancelMoveTo` (no proximity bands)
- Calm resume: lock if at post, else walk immediately
- Return tick removed (no always-on wander scan)
- Far/near arrival polls restored. The post Area experiment missed arrivals
  on Blackpearl, leaving retries to a single position check every 30 s.
