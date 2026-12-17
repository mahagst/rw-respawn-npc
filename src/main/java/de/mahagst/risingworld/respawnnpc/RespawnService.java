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
	/**
	 * Startup overdue and failed-spawn retry delay. Crude 30s loop;
	 * needs more observation/tests and may get a smarter backoff later.
	 */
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
	/** Rows from {@link #loadMaps()} consumed by {@link #start()}. */
	private List<RespawnNpc> startupRows;
	/** False after {@link #disable()} so leftover enqueue callbacks no-op. */
	private boolean running;

	/** Fired after a successful {@link #spawnReplacement} (guard walks if post exists). */
	private BiConsumer<Long, Npc> onBodyReplaced = (id, npc) -> {
	};
	/** Fired after a successful DB delete in {@link #drop} so guard RAM is cleared. */
	private LongConsumer onRespawnRemoved = id -> {
	};
	/** Fired after a death timer is scheduled so guard can drop proximity until respawn. */
	private LongConsumer onPending = id -> {
	};

	public RespawnService(Plugin plugin, RespawnRepository repository) {
		this.plugin = plugin;
		this.repository = repository;
	}

	/**
	 * Wire guard callbacks. Nulls become no-ops.
	 *
	 * @param onBodyReplaced   after spawn/rebind (respawnId, new body)
	 * @param onRespawnRemoved after successful remove (respawnId)
	 * @param onPending        after a death timer is started (respawnId)
	 */
	public void setGuardHooks(
			BiConsumer<Long, Npc> onBodyReplaced,
			LongConsumer onRespawnRemoved,
			LongConsumer onPending) {
		this.onBodyReplaced = onBodyReplaced != null ? onBodyReplaced : (id, npc) -> {
		};
		this.onRespawnRemoved = onRespawnRemoved != null ? onRespawnRemoved : id -> {
		};
		this.onPending = onPending != null ? onPending : id -> {
		};
	}

	/**
	 * Load RAM maps from one {@code findAll}. Does not resume timers or spawn overdue bodies.
	 *
	 * @return false if the query failed (logged); RAM is left unchanged
	 */
	public boolean loadMaps() {
		Optional<List<RespawnNpc>> all = repository.findAll();
		if (all.isEmpty()) {
			System.out.println("[RespawnNpc] Failed to load respawn_npcs");
			return false;
		}
		npcIdToRespawnId.clear();
		byRespawnId.clear();
		List<RespawnNpc> rows = all.get();
		for (RespawnNpc saved : rows) {
			bind(saved.respawnId(), saved.currentNpcId(), saved.intervalSeconds());
		}
		startupRows = rows;
		return true;
	}

	/**
	 * Resume pending death timers (overdue after {@link #RETRY_DELAY_SECONDS}, else remaining delay)
	 * and register the death listener. Does not spawn synchronously.
	 * Converts legacy unix {@code next_respawn} values to {@link Server#getIngameTimestamp()} once.
	 * Call after guard posts are loaded so spawn hooks see posts.
	 */
	public void start() {
		running = true;
		List<RespawnNpc> rows = startupRows;
		startupRows = null;
		int pendingCount = 0;
		if (rows != null) {
			for (RespawnNpc saved : rows) {
				Long next = saved.nextRespawn();
				if (next == null) {
					continue;
				}
				next = migrateLegacyNextRespawn(saved.respawnId(), next);
				if (next == null) {
					continue;
				}
				pendingCount++;
				long now = worldNow();
				if (next <= now) {
					scheduleRetry(saved.respawnId());
				} else {
					schedule(saved.respawnId(), (next - now) / 1000f);
				}
			}
		}
		PluginLog.respawn("start maps=" + byRespawnId.size() + " pendingTimers=" + pendingCount);
		plugin.registerEventListener(this);
	}

	/**
	 * Cancel timers, drop RAM maps and {@link #startupRows}, unregister the death listener.
	 * Safe if {@link #start()} never ran (load-fail abort).
	 */
	public void disable() {
		boolean started = running;
		PluginLog.respawn("disable started=" + started + " maps=" + byRespawnId.size());
		running = false;
		cancelAllTimers();
		npcIdToRespawnId.clear();
		byRespawnId.clear();
		startupRows = null;
		if (started) {
			plugin.unregisterEventListener(this);
		}
	}

	/**
	 * Command lookup by respawn id. Sends chat on missing row or DB error.
	 *
	 * @return empty if the caller should stop
	 */
	public Optional<RespawnNpc> require(Player player, long respawnId) {
		RespawnRepository.FindResult result = repository.find(respawnId);
		if (!result.ok()) {
			commandFail(player, "load", respawnId, "database query failed");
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

	/**
	 * Living world NPC for a respawn id via RAM {@link RespawnState#npcId} + {@link World#getNpc}.
	 * Empty if unknown, unloaded, or dead. No DB read.
	 */
	public Optional<Npc> livingNpcForRespawn(long respawnId) {
		RespawnState state = byRespawnId.get(respawnId);
		if (state == null) {
			return Optional.empty();
		}
		Npc npc = World.getNpc(state.npcId);
		if (npc == null || npc.isDead()) {
			return Optional.empty();
		}
		return Optional.of(npc);
	}

	/**
	 * RAM lookup: living body global id -> respawn_id. Empty if this body is not registered.
	 * Hot path for guard alert events; no DB read.
	 */
	public Optional<Long> respawnIdForNpc(long npcId) {
		return Optional.ofNullable(npcIdToRespawnId.get(npcId));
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
			commandFail(player, "make-respawn", "database insert failed");
			return;
		}
		long respawnId = id.get();
		bind(respawnId, npc.getGlobalID(), intervalSeconds);
		PluginLog.respawn("#" + respawnId + " register npc=" + npc.getGlobalID()
				+ " interval=" + intervalSeconds + "s");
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
				commandFail(player, "respawn-update timer", saved.respawnId(), "database write failed");
				return;
			}
			RespawnState state = byRespawnId.get(saved.respawnId());
			if (state != null) {
				state.intervalSeconds = intervalSeconds;
			}
			PluginLog.respawn("#" + saved.respawnId() + " update timer=" + intervalSeconds + "s");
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
				commandFail(
						player,
						doPose ? "respawn-update all" : "respawn-update snapshot",
						saved.respawnId(),
						"database write failed");
				return;
			}
			PluginLog.respawn("#" + saved.respawnId() + " update "
					+ (doPose ? "snapshot+pose" : "snapshot"));
			player.sendTextMessage(doPose
					? "Snapshot and spawn pose updated (#" + saved.respawnId() + ")."
					: "Snapshot updated (#" + saved.respawnId() + ").");
			return;
		}

		if (!doPose) {
			return;
		}
		if (!repository.setSpawnPose(saved.respawnId(), posX, posY, posZ, yaw)) {
			commandFail(player, "respawn-update pose", saved.respawnId(), "database write failed");
			return;
		}
		PluginLog.respawn("#" + saved.respawnId() + " update pose");
		player.sendTextMessage("Spawn pose updated (#" + saved.respawnId() + ").");
	}

	/**
	 * {@code /respawn-now}: replace the body immediately.
	 * A still-living body is unbound and deleted before the new spawn.
	 * Failed spawn schedules {@link #scheduleRetry} so the RAM timer stays in place.
	 */
	public void now(Player player, RespawnNpc saved) {
		PluginLog.respawn("#" + saved.respawnId() + " now (force replace)");
		if (!spawnReplacement(saved)) {
			commandFail(player, "respawn-now", saved.respawnId(), "could not spawn replacement NPC");
			scheduleRetry(saved.respawnId());
			return;
		}
		player.sendTextMessage("NPC reset.");
	}

	/** {@code /respawn-remove}: drop DB, timers, guard hook, RAM maps. Living NPC stays in world. */
	public void remove(Player player, RespawnNpc saved) {
		PluginLog.respawn("#" + saved.respawnId() + " remove");
		if (!drop(saved)) {
			commandFail(player, "respawn-remove", saved.respawnId(), "database delete failed");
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
			PluginLog.respawn("#" + respawnId + " death ignored state=" + (state != null)
					+ " timer=" + (state != null && state.timer != null));
			return;
		}
		PluginLog.respawn("#" + respawnId + " death npc=" + npcId + " interval=" + state.intervalSeconds + "s");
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
	 * Failure keeps {@code next_respawn} and schedules {@link #scheduleRetry}.
	 */
	private void onRespawnDue(long respawnId, int generation) {
		if (!running) {
			PluginLog.respawn("#" + respawnId + " due ignored (not running) gen=" + generation);
			return;
		}
		RespawnState state = byRespawnId.get(respawnId);
		if (state == null || state.generation != generation) {
			PluginLog.respawn("#" + respawnId + " due ignored state=" + (state != null)
					+ " gen=" + generation + " stateGen=" + (state != null ? state.generation : -1));
			return;
		}
		PluginLog.respawn("#" + respawnId + " due gen=" + generation);
		cancelTimer(state);
		RespawnRepository.FindResult result = repository.find(respawnId);
		if (!result.ok()) {
			System.out.println("[RespawnNpc] DB read failed on respawn due #" + respawnId);
			scheduleRetry(respawnId);
			return;
		}
		if (result.row().isEmpty()) {
			PluginLog.respawn("#" + respawnId + " due row missing -> unbind");
			unbind(respawnId);
			return;
		}
		RespawnNpc saved = result.row().get();
		Long next = saved.nextRespawn();
		if (next == null) {
			PluginLog.respawn("#" + respawnId + " due next_respawn null");
			return;
		}
		long now = worldNow();
		if (next > now) {
			float delay = (next - now) / 1000f;
			PluginLog.respawn("#" + respawnId + " due early (pause?) reschedule " + delay + "s");
			schedule(respawnId, delay);
			return;
		}
		if (!spawnReplacement(saved)) {
			PluginLog.respawn("#" + respawnId + " due spawn failed -> retry");
			scheduleRetry(respawnId);
		}
	}

	/**
	 * Drop a still-living body first, then spawn at the register-time pose and apply the snapshot.
	 * Spawning while the old body is still alive leaves behaviour overrides on the fresh NPC
	 * (observed with {@code /respawn-now}; a death respawn already has no living body).
	 * Unbind before {@code delete()} so a death event for the old id is ignored.
	 * Rebind RAM maps + DB {@code current_npc_id}, clear pending, fire {@link #onBodyReplaced}.
	 * Cancels a still-running timer only after a successful exchange.
	 * Caller schedules {@link #scheduleRetry} on failure so no default body is left without a timer.
	 * A failed spawn after the old body was deleted leaves a gap until that retry.
	 *
	 * @return false if spawn, apply, or DB write failed
	 */
	private boolean spawnReplacement(RespawnNpc saved) {
		RespawnState state = byRespawnId.get(saved.respawnId());
		long oldId = saved.currentNpcId();
		Npc living = World.getNpc(oldId);
		PluginLog.respawn("#" + saved.respawnId() + " spawnReplacement oldNpc=" + oldId
				+ " living=" + (living != null && !living.isDead()));
		npcIdToRespawnId.remove(oldId);
		if (living != null && !living.isDead()) {
			npcIdToRespawnId.remove(living.getGlobalID());
			living.delete();
			PluginLog.respawn("#" + saved.respawnId() + " deleted living body " + oldId);
		}
		Vector3f pos = new Vector3f(saved.posX(), saved.posY(), saved.posZ());
		Quaternion rot = new Quaternion().fromAngles(0f, saved.yaw(), 0f);
		Npc spawned = World.spawnNpc(saved.typeId(), saved.variant(), pos, rot, false);
		if (spawned == null) {
			System.out.println("[RespawnNpc] spawnNpc returned null for #" + saved.respawnId());
			return false;
		}
		try {
			NpcSnapshot.apply(spawned, saved);
		} catch (RuntimeException e) {
			e.printStackTrace();
			System.out.println("[RespawnNpc] apply failed for #" + saved.respawnId() + "; deleting spawned NPC");
			spawned.delete();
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
		PluginLog.respawn("#" + saved.respawnId() + " spawn ok newNpc=" + newId
				+ " pos=(" + saved.posX() + "," + saved.posY() + "," + saved.posZ() + ")");
		onBodyReplaced.accept(saved.respawnId(), spawned);
		return true;
	}

	/** DB delete first; on success cancel timer, guard hook, clear RAM. */
	private boolean drop(RespawnNpc saved) {
		if (!repository.delete(saved.respawnId())) {
			return false;
		}
		unbind(saved.respawnId());
		onRespawnRemoved.accept(saved.respawnId());
		npcIdToRespawnId.remove(saved.currentNpcId());
		return true;
	}

	/** One-shot retry after a failed or overdue spawn. See {@link #RETRY_DELAY_SECONDS}. */
	private void scheduleRetry(long respawnId) {
		schedule(respawnId, RETRY_DELAY_SECONDS);
	}

	/** Replace any existing timer with a one-shot that enqueues {@link #onRespawnDue}. */
	private void schedule(long respawnId, float delaySeconds) {
		RespawnState state = byRespawnId.get(respawnId);
		if (state == null) {
			PluginLog.respawn("#" + respawnId + " schedule skipped (no state)");
			return;
		}
		cancelTimer(state);
		int generation = state.generation;
		float delay = Math.max(delaySeconds, 0.1f);
		PluginLog.respawn("#" + respawnId + " schedule delay=" + delay + "s gen=" + generation);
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
		RespawnState state = byRespawnId.get(respawnId);
		if (state == null) {
			state = new RespawnState();
			byRespawnId.put(respawnId, state);
		} else if (state.npcId != npcId) {
			npcIdToRespawnId.remove(state.npcId);
		}
		state.npcId = npcId;
		state.intervalSeconds = intervalSeconds;
		npcIdToRespawnId.put(npcId, respawnId);
		PluginLog.respawn("#" + respawnId + " bind npc=" + npcId + " interval=" + intervalSeconds + "s");
	}

	private void unbind(long respawnId) {
		RespawnState state = byRespawnId.remove(respawnId);
		if (state == null) {
			PluginLog.respawn("#" + respawnId + " unbind skipped (no state)");
			return;
		}
		cancelTimer(state);
		npcIdToRespawnId.remove(state.npcId);
		PluginLog.respawn("#" + respawnId + " unbind oldNpc=" + state.npcId);
	}

	private static void commandFail(Player player, String operation, long respawnId, String detail) {
		commandFail(player, operation + " (#" + respawnId + ")", detail);
	}

	private static void commandFail(Player player, String operation, String detail) {
		player.sendTextMessage("<color=#ff6666>Failed:</color> " + operation
				+ "\n  <color=#aaaaaa>" + detail + "</color>");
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
