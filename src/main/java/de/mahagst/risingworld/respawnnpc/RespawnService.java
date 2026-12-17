package de.mahagst.risingworld.respawnnpc;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;

import net.risingworld.api.Plugin;
import net.risingworld.api.Server;
import net.risingworld.api.Timer;
import net.risingworld.api.World;
import net.risingworld.api.events.EventMethod;
import net.risingworld.api.events.Listener;
import net.risingworld.api.events.npc.NpcDeathEvent;
import net.risingworld.api.objects.Npc;
import net.risingworld.api.objects.Player;
import net.risingworld.api.utils.Quaternion;
import net.risingworld.api.utils.Vector3f;

/**
 * Respawn domain logic: RAM id maps, death -> one-shot timer, spawn replacement, register/update commands.
 * Snapshot is captured at register/{@code /respawn-update}, never on death.
 * Pending due times use {@link Server#getIngameTimestamp()} (world time); pause does not advance them.
 * Guard behaviour lives in {@code GuardService}; this class only fires hooks after spawn/remove/pending.
 */
public final class RespawnService implements Listener {
	/** Cap for interval after converting minutes (24h). */
	static final int MAX_INTERVAL_SECONDS = 24 * 60 * 60;
	/** Effective delay when /make-respawn gets 0 or negative minutes (quick test). */
	static final int MIN_TEST_SECONDS = 1;
	/** Delay for overdue rows at startup and failed respawns. */
	private static final float RETRY_DELAY_SECONDS = 30f;
	/**
	 * Values at or above this are treated as legacy unix {@code next_respawn}
	 * (pre-ingame-timestamp). ~2001-09-09 in wall-clock ms; playtime ms stay far below.
	 */
	private static final long LEGACY_UNIX_NEXT_RESPAWN_MIN = 1_000_000_000_000L;

	private final Plugin plugin;
	private final RespawnRepository repository;

	/** Fast death filter: living body global id -> respawn_id. */
	private final Map<Long, Long> npcIdToRespawnId = new HashMap<>();
	/** Per respawn_id: living npc id, interval, pending timer, generation. */
	private final Map<Long, RespawnState> byRespawnId = new HashMap<>();
	/** False after {@link #disable()} so leftover enqueue callbacks no-op. */
	private boolean running;

	private BiConsumer<Long, Npc> onBodyReplaced;
	private LongConsumer onRespawnRemoved;
	private LongConsumer onPending;

	/** Create an idle service. Wire guard hooks before starting timers. */
	public RespawnService(Plugin plugin, RespawnRepository repository) {
		this.plugin = plugin;
		this.repository = repository;
	}

	/**
	 * Wire the three required guard callbacks before {@link #start(List)}.
	 *
	 * @param onBodyReplaced   after successful snapshot apply (respawnId, new body)
	 * @param onRespawnRemoved after successful remove (respawnId)
	 * @param onPending        after a death or retry timer is started (respawnId)
	 */
	public void setGuardHooks(
			BiConsumer<Long, Npc> onBodyReplaced,
			LongConsumer onRespawnRemoved,
			LongConsumer onPending) {
		this.onBodyReplaced = onBodyReplaced;
		this.onRespawnRemoved = onRespawnRemoved;
		this.onPending = onPending;
	}

	/**
	 * Load RAM maps from one {@code findAll}. Does not resume timers or spawn overdue bodies.
	 *
	 * @return rows for {@link #start(List)}, or an empty optional on query failure
	 */
	public Optional<List<RespawnNpc>> loadMaps() {
		Optional<List<RespawnNpc>> all = repository.findAll();
		if (all.isEmpty()) {
			System.out.println("[RespawnNpc] Failed to load respawn_npcs");
			return all;
		}
		npcIdToRespawnId.clear();
		byRespawnId.clear();
		for (RespawnNpc saved : all.get()) {
			bind(saved.respawnId(), saved.currentNpcId(), saved.intervalSeconds());
		}
		return all;
	}

	/**
	 * Resume pending death timers (overdue after {@link #RETRY_DELAY_SECONDS}, else remaining delay)
	 * and register the death listener. Does not spawn synchronously.
	 * Converts legacy unix {@code next_respawn} values to {@link Server#getIngameTimestamp()} once.
	 * Call after guard posts are loaded so spawn hooks see posts.
	 *
	 * @param rows startup rows returned by {@link #loadMaps()}
	 */
	public void start(List<RespawnNpc> rows) {
		for (RespawnNpc saved : rows) {
			if (saved.nextRespawn() == null) {
				continue;
			}
			Long next = migrateLegacyNextRespawn(saved.respawnId(), saved.nextRespawn());
			if (next != null) {
				long remainingMs = next - worldNow();
				schedule(saved.respawnId(), remainingMs <= 0 ? RETRY_DELAY_SECONDS : remainingMs / 1000f);
			}
		}
		plugin.registerEventListener(this);
		running = true;
	}

	/**
	 * Cancel timers, drop RAM maps and unregister the death listener.
	 * Safe if {@link #start(List)} never ran (load-fail abort).
	 */
	public void disable() {
		if (running) {
			running = false;
			plugin.unregisterEventListener(this);
		}
		cancelAllTimers();
		npcIdToRespawnId.clear();
		byRespawnId.clear();
	}

	/**
	 * Command lookup by respawn id. Sends chat on missing row or DB error.
	 *
	 * @return empty if the caller should stop
	 */
	public Optional<RespawnNpc> require(Player player, long respawnId) {
		RespawnRepository.FindResult result = repository.find(respawnId);
		if (!result.ok()) {
			RespawnFormat.fail(player, "load", respawnId, "database query failed");
			return Optional.empty();
		}
		if (result.row().isEmpty()) {
			player.sendTextMessage("Respawn #" + respawnId + " not found.");
			return Optional.empty();
		}
		return result.row();
	}

	/**
	 * Command lookup by living body. RAM map first, then PK load.
	 *
	 * @return empty if the caller should stop
	 */
	public Optional<RespawnNpc> requireByNpc(Player player, Npc npc) {
		Long respawnId = npcIdToRespawnId.get(npc.getGlobalID());
		if (respawnId == null) {
			player.sendTextMessage("NPC is not registered.");
			return Optional.empty();
		}
		return require(player, respawnId);
	}

	/** Check registration in RAM even if the body is dead or unloaded. */
	public boolean isRegistered(long respawnId) {
		return byRespawnId.containsKey(respawnId);
	}

	/** Return the current body, or null if unknown, unloaded or dead. No DB read. */
	public Npc livingNpcForRespawn(long respawnId) {
		RespawnState state = byRespawnId.get(respawnId);
		Npc npc = state == null ? null : World.getNpc(state.npcId);
		return npc != null && !npc.isDead() ? npc : null;
	}

	/** RAM lookup for guard alerts. Returns null for unregistered bodies. */
	public Long respawnIdForNpc(long npcId) {
		return npcIdToRespawnId.get(npcId);
	}

	/**
	 * Convert admin minutes to stored seconds: {@code <=0} -> {@link #MIN_TEST_SECONDS},
	 * else minutes*60 capped at {@link #MAX_INTERVAL_SECONDS}.
	 */
	static int intervalSecondsFromMinutes(int minutes) {
		if (minutes <= 0) {
			return MIN_TEST_SECONDS;
		}
		return Math.min(minutes, MAX_INTERVAL_SECONDS / 60) * 60;
	}

	/**
	 * {@code /make-respawn}: capture snapshot from the NPC, spawn pose from the player, insert DB + RAM maps.
	 * Fails if this body is already registered.
	 */
	public void register(Player player, Npc npc, int intervalSeconds) {
		Long existingId = npcIdToRespawnId.get(npc.getGlobalID());
		if (existingId != null) {
			player.sendTextMessage("NPC is already registered (#" + existingId
					+ "). Use /respawn-update ...");
			return;
		}
		Vector3f spawnPos = player.getPosition();
		if (spawnPos == null) {
			player.sendTextMessage("Could not read player position.");
			return;
		}
		float yaw = Pose.lookYaw(player.getViewDirection(), player.getRotation());
		RespawnNpc snapshot = NpcSnapshot.capture(
				npc, spawnPos, yaw, 0L, intervalSeconds, null, System.currentTimeMillis());
		Optional<Long> id = repository.insert(snapshot);
		if (id.isEmpty()) {
			RespawnFormat.fail(player, "make-respawn", "database insert failed");
			return;
		}
		long respawnId = id.get();
		bind(respawnId, npc.getGlobalID(), intervalSeconds);
		player.sendTextMessage("Respawn NPC created (#" + respawnId + "). Interval: " + intervalSeconds + "s"
				+ " (spawn at your position)");
	}

	/**
	 * {@code /respawn-update}: snapshot, pose, both in one SQL write, or timer only.
	 * Pose never touches the guard post. Timer does not restart a pending timer.
	 *
	 * @param focusedNpc    live body for snapshot; may be null for pose/timer with {@code #id}
	 * @param timerMinutes  non-null for timer-only mode (snapshot/pose flags ignored)
	 */
	public void update(
			Player player,
			RespawnNpc saved,
			Npc focusedNpc,
			boolean doSnapshot,
			boolean doPose,
			Integer timerMinutes) {
		if (timerMinutes != null) {
			int intervalSeconds = intervalSecondsFromMinutes(timerMinutes);
			if (saved.intervalSeconds() == intervalSeconds) {
				player.sendTextMessage("Interval not changed (already " + intervalSeconds + "s).");
				return;
			}
			if (!repository.setIntervalSeconds(saved.respawnId(), intervalSeconds)) {
				RespawnFormat.fail(player, "respawn-update timer", saved.respawnId(), "database write failed");
				return;
			}
			RespawnState state = byRespawnId.get(saved.respawnId());
			if (state != null) {
				state.intervalSeconds = intervalSeconds;
			}
			player.sendTextMessage("Interval updated to " + intervalSeconds + "s (#" + saved.respawnId() + ").");
			return;
		}

		Npc live = null;
		if (doSnapshot) {
			live = resolveLiveForSnapshot(player, saved, focusedNpc);
			if (live == null) {
				return;
			}
		}

		float posX = saved.posX();
		float posY = saved.posY();
		float posZ = saved.posZ();
		float yaw = saved.yaw();
		if (doPose) {
			Vector3f spawnPos = player.getPosition();
			if (spawnPos == null) {
				player.sendTextMessage("Could not read player position.");
				return;
			}
			posX = spawnPos.x;
			posY = spawnPos.y;
			posZ = spawnPos.z;
			yaw = Pose.lookYaw(player.getViewDirection(), player.getRotation());
		}

		if (doSnapshot) {
			RespawnNpc snapshot = NpcSnapshot.capture(
					live,
					new Vector3f(posX, posY, posZ),
					yaw,
					saved.respawnId(),
					saved.intervalSeconds(),
					saved.nextRespawn(),
					saved.createdAt());
			boolean ok = doPose
					? repository.replaceSnapshotAndPose(snapshot)
					: repository.replaceSnapshot(snapshot);
			if (!ok) {
				RespawnFormat.fail(
						player,
						doPose ? "respawn-update all" : "respawn-update snapshot",
						saved.respawnId(),
						"database write failed");
				return;
			}
			player.sendTextMessage(doPose
					? "Snapshot and spawn pose updated (#" + saved.respawnId() + ")."
					: "Snapshot updated (#" + saved.respawnId() + ").");
			return;
		}

		if (!repository.setSpawnPose(saved.respawnId(), posX, posY, posZ, yaw)) {
			RespawnFormat.fail(player, "respawn-update pose", saved.respawnId(), "database write failed");
			return;
		}
		player.sendTextMessage("Spawn pose updated (#" + saved.respawnId() + ").");
	}

	/**
	 * {@code /respawn-now}: replace the body immediately.
	 * A still-living body is unbound and deleted before the new spawn.
	 * Failed spawn schedules {@link #scheduleRetry} so the RAM timer stays in place.
	 */
	public void now(Player player, RespawnNpc saved) {
		if (!spawnReplacement(saved)) {
			RespawnFormat.fail(player, "respawn-now", saved.respawnId(), "could not spawn replacement NPC");
			scheduleRetry(saved.respawnId());
			return;
		}
		player.sendTextMessage("NPC reset.");
	}

	/** {@code /respawn-remove}: drop DB, timers, guard hook, RAM maps. Living NPC stays in world. */
	public void remove(Player player, RespawnNpc saved) {
		if (!drop(saved)) {
			RespawnFormat.fail(player, "respawn-remove", saved.respawnId(), "database delete failed");
			return;
		}
		player.sendTextMessage("NPC removed.");
	}

	/**
	 * All rows for {@code /respawn-list}. Empty optional means the query failed (already logged).
	 */
	public Optional<List<RespawnNpc>> loadAll() {
		return repository.findAll();
	}

	/** True when a RAM one-shot timer is live for this respawn id. */
	public boolean hasPendingTimer(long respawnId) {
		RespawnState state = byRespawnId.get(respawnId);
		return state != null && state.timer != null;
	}

	/**
	 * Death hot path: unknown body / already pending -> return.
	 * Else write {@code next_respawn} in world time, schedule one-shot timer from RAM interval.
	 */
	@EventMethod
	public void onNpcDeath(NpcDeathEvent event) {
		if (event.isCancelled()) {
			return;
		}
		Npc npc = event.getNpc();
		if (npc == null) {
			return;
		}
		long npcId = npc.getGlobalID();
		Long respawnId = npcIdToRespawnId.get(npcId);
		if (respawnId == null) {
			return;
		}
		RespawnState state = byRespawnId.get(respawnId);
		if (state == null || state.timer != null) {
			return;
		}
		if (!repository.setNextRespawn(respawnId, worldNow() + state.intervalSeconds * 1000L)) {
			System.out.println("[RespawnNpc] Failed to persist next_respawn for #" + respawnId);
			return;
		}
		schedule(respawnId, state.intervalSeconds);
	}

	private Npc resolveLiveForSnapshot(Player player, RespawnNpc saved, Npc focusedNpc) {
		Npc live = focusedNpc;
		if (live == null) {
			live = World.getNpc(saved.currentNpcId());
		}
		if (live == null || live.isDead()) {
			player.sendTextMessage("NPC #" + saved.respawnId() + " is not alive; cannot update snapshot.");
			return null;
		}
		if (live.isTransient()) {
			player.sendTextMessage("Transient NPCs are not supported.");
			return null;
		}
		return live;
	}

	/**
	 * Timer fired: consume this generation, then load row and {@link #spawnReplacement}.
	 * Re-checks world time so a session {@link Timer} that fired during pause does not spawn early.
	 * Retry an already pending row without overwriting its due time on read or spawn failure.
	 */
	private void onRespawnDue(long respawnId, int generation) {
		if (!running) {
			return;
		}
		RespawnState state = byRespawnId.get(respawnId);
		if (state == null || state.generation != generation) {
			return;
		}
		cancelTimer(state);
		RespawnRepository.FindResult result = repository.find(respawnId);
		if (!result.ok()) {
			System.out.println("[RespawnNpc] DB read failed on respawn due #" + respawnId);
			schedule(respawnId, RETRY_DELAY_SECONDS);
			return;
		}
		if (result.row().isEmpty()) {
			unbind(respawnId);
			return;
		}
		RespawnNpc saved = result.row().get();
		Long next = saved.nextRespawn();
		if (next == null) {
			return;
		}
		long now = worldNow();
		if (next > now) {
			float delay = (next - now) / 1000f;
			schedule(respawnId, delay);
			return;
		}
		if (!spawnReplacement(saved)) {
			schedule(respawnId, RETRY_DELAY_SECONDS);
		}
	}

	/**
	 * Drop a still-living body first, then spawn at the register-time pose.
	 * Spawning while the old body is still alive leaves behaviour overrides on the fresh NPC
	 * (observed with {@code /respawn-now}; a death respawn already has no living body).
	 * Unbind before {@code delete()} so a death event for the old id is ignored.
	 * Rebind RAM maps + DB {@code current_npc_id} immediately; snapshot apply is deferred one
	 * {@link Plugin#enqueue} tick so the client can ingest the bare spawn packet first
	 * (immediate apply often drops clothes/weapon until relog). {@link #onBodyReplaced} runs
	 * after a successful apply. Cancels a still-running timer only after a successful exchange.
	 * Caller schedules a retry on sync failure; apply failure retries itself.
	 * A failed spawn after the old body was deleted leaves a gap until that retry.
	 *
	 * @return false if spawn or DB write failed (apply runs async)
	 */
	private boolean spawnReplacement(RespawnNpc saved) {
		RespawnState state = byRespawnId.get(saved.respawnId());
		long oldId = saved.currentNpcId();
		Npc living = World.getNpc(oldId);
		npcIdToRespawnId.remove(oldId);
		if (living != null && !living.isDead()) {
			living.delete();
		}
		Vector3f pos = new Vector3f(saved.posX(), saved.posY(), saved.posZ());
		Quaternion rot = new Quaternion().fromAngles(0f, saved.yaw(), 0f);
		Npc spawned = World.spawnNpc(saved.typeId(), saved.variant(), pos, rot, false);
		if (spawned == null) {
			System.out.println("[RespawnNpc] spawnNpc returned null for #" + saved.respawnId());
			return false;
		}
		long newId = spawned.getGlobalID();
		if (!repository.completeRespawn(saved.respawnId(), newId)) {
			System.out.println("[RespawnNpc] completeRespawn failed for #" + saved.respawnId());
			spawned.delete();
			return false;
		}
		if (state != null) {
			state.npcId = newId;
			cancelTimer(state);
		}
		npcIdToRespawnId.put(newId, saved.respawnId());
		plugin.enqueue(() -> applySnapshotAfterSpawn(saved, newId));
		return true;
	}

	/**
	 * A remove, replacement or death between spawn and apply owns the new state.
	 * A stale callback must not re-arm a retry or overwrite a death timer.
	 */
	private void applySnapshotAfterSpawn(RespawnNpc saved, long newId) {
		RespawnState state = byRespawnId.get(saved.respawnId());
		if (!running || state == null || state.npcId != newId || state.timer != null) {
			return;
		}
		Npc spawned = World.getNpc(newId);
		if (spawned == null || spawned.isDead()) {
			System.out.println("[RespawnNpc] spawn body gone before apply for #" + saved.respawnId());
			scheduleRetry(saved.respawnId());
			return;
		}
		try {
			NpcSnapshot.apply(spawned, saved);
		} catch (RuntimeException e) {
			e.printStackTrace();
			System.out.println("[RespawnNpc] apply failed for #" + saved.respawnId() + "; deleting spawned NPC");
			npcIdToRespawnId.remove(newId);
			spawned.delete();
			scheduleRetry(saved.respawnId());
			return;
		}
		onBodyReplaced.accept(saved.respawnId(), spawned);
	}

	/** DB delete first; on success cancel timer, guard hook, clear RAM. */
	private boolean drop(RespawnNpc saved) {
		if (!repository.delete(saved.respawnId())) {
			return false;
		}
		unbind(saved.respawnId());
		onRespawnRemoved.accept(saved.respawnId());
		return true;
	}

	/**
	 * Manual resets can start idle and completeRespawn clears next_respawn before apply.
	 * Persist a due row first, or onRespawnDue would discard the retry as idle.
	 */
	private void scheduleRetry(long respawnId) {
		if (!repository.setNextRespawn(respawnId, worldNow())) {
			System.out.println("[RespawnNpc] Failed to persist retry for #" + respawnId);
			return;
		}
		schedule(respawnId, RETRY_DELAY_SECONDS);
	}

	/** Replace any existing timer with a one-shot that enqueues {@link #onRespawnDue}. */
	private void schedule(long respawnId, float delaySeconds) {
		RespawnState state = byRespawnId.get(respawnId);
		if (state == null) {
			return;
		}
		cancelTimer(state);
		int generation = state.generation;
		float delay = Math.max(delaySeconds, 0.1f);
		Timer timer = new Timer(1f, delay, 0, () -> plugin.enqueue(() -> onRespawnDue(respawnId, generation)));
		state.timer = timer;
		timer.start();
		onPending.accept(respawnId);
	}

	/** Invalidate generation so already-enqueued work no-ops, then kill the RW timer. */
	private void cancelTimer(RespawnState state) {
		state.generation++;
		if (state.timer != null && !state.timer.isKilled()) {
			state.timer.kill();
		}
		state.timer = null;
	}

	private void cancelAllTimers() {
		for (RespawnState state : byRespawnId.values()) {
			cancelTimer(state);
		}
	}

	private void bind(long respawnId, long npcId, int intervalSeconds) {
		RespawnState state = new RespawnState();
		state.npcId = npcId;
		state.intervalSeconds = intervalSeconds;
		byRespawnId.put(respawnId, state);
		npcIdToRespawnId.put(npcId, respawnId);
	}

	private void unbind(long respawnId) {
		RespawnState state = byRespawnId.remove(respawnId);
		if (state == null) {
			return;
		}
		cancelTimer(state);
		npcIdToRespawnId.remove(state.npcId);
	}

	/**
	 * Accumulated active world time in ms ({@link Server#getIngameTimestamp()}).
	 * Pause and empty-world idle do not advance this clock.
	 */
	private static long worldNow() {
		return Server.getIngameTimestamp();
	}

	/**
	 * One-shot: rewrite unix-ms {@code next_respawn} to world time, preserving remaining delay.
	 *
	 * @return converted due time, or {@code next} unchanged; {@code null} if the DB rewrite failed
	 */
	private Long migrateLegacyNextRespawn(long respawnId, long next) {
		if (next < LEGACY_UNIX_NEXT_RESPAWN_MIN) {
			return next;
		}
		long remainingMs = Math.max(0L, next - System.currentTimeMillis());
		long converted = worldNow() + remainingMs;
		if (!repository.setNextRespawn(respawnId, converted)) {
			System.out.println("[RespawnNpc] Failed to migrate legacy next_respawn for #" + respawnId);
			return null;
		}
		System.out.println("[RespawnNpc] Migrated legacy next_respawn for #" + respawnId
				+ " (remaining " + (remainingMs / 1000) + "s)");
		return converted;
	}

	/**
	 * Runtime row: living body, interval cache, at most one pending timer.
	 * {@code generation} invalidates already-enqueued timer work after cancel.
	 */
	private static final class RespawnState {
		long npcId;
		int intervalSeconds;
		Timer timer;
		int generation;
	}
}
