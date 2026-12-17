package de.mahagst.risingworld.respawnnpc.guard;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongFunction;

import de.mahagst.risingworld.respawnnpc.Pose;
import de.mahagst.risingworld.respawnnpc.RespawnRepository;
import net.risingworld.api.Plugin;
import net.risingworld.api.Timer;
import net.risingworld.api.World;
import net.risingworld.api.events.EventMethod;
import net.risingworld.api.events.Listener;
import net.risingworld.api.events.npc.NpcAlertChangeEvent;
import net.risingworld.api.objects.Npc;
import net.risingworld.api.objects.Player;
import net.risingworld.api.utils.Quaternion;
import net.risingworld.api.utils.Vector3f;

/**
 * Guard posts, watches, walk/turn/lock. Hot path never hits the DB;
 * persistence is load on enable / save on make / clear on remove.
 * <p>
 * Flow: after spawn (or {@code /make-guard}), wait briefly, {@code moveTo} the post,
 * far-poll until within {@value #NEAR_DIST}, then near-poll until {@value #ARRIVE_DIST},
 * step-turn to post yaw, then {@code setLocked(true)}.
 * While walking (including turn), a {@link Watch} is kept in {@link #watches}; after lock the watch is removed.
 * A slow return tick sends living {@code away} guards back to the post ({@code startWalk}).
 * Walk {@code moveTo} is re-issued after {@link #WALK_TIMEOUT_SECONDS} without arrive.
 * <p>
 * Combat: {@link NpcAlertChangeEvent} enters/leaves {@code combat} (walk cancelled via
 * {@link Npc#cancelMoveTo()}). Walk/return ticks also gate on {@link Npc#isAlerted()} as a
 * safety belt. Combat NPCs are ignored by walk/return ticks. Pending death timers drop out
 * until a new body.
 */
public final class GuardService implements Listener {
	/** Delay after body spawn before issuing {@code moveTo} (lets the body settle). */
	private static final float SETTLE_SECONDS = 2f;
	/** Horizontal arrive threshold in world units (xz) -- start turn/lock. */
	private static final float ARRIVE_DIST = 0.1f;
	private static final float ARRIVE_DIST_SQ = ARRIVE_DIST * ARRIVE_DIST;
	/** Within this xz distance the near-poll runs (faster arrive checks). */
	private static final float NEAR_DIST = 1f;
	private static final float NEAR_DIST_SQ = NEAR_DIST * NEAR_DIST;
	/** Far walk poll while watches exist but outside {@link #NEAR_DIST} (0.5 Hz). */
	private static final float TICK_SECONDS = 2f;
	/** Near walk poll while at least one watch is within {@link #NEAR_DIST}. */
	private static final float NEAR_TICK_SECONDS = 0.25f;
	/** Re-issue {@code moveTo} if still not arrived after this many seconds. */
	private static final float WALK_TIMEOUT_SECONDS = 30f;
	private static final long WALK_TIMEOUT_MS = (long) (WALK_TIMEOUT_SECONDS * 1000f);
	/** Slow scan: living {@code away} guards get {@link #startWalk}. */
	private static final float RETURN_SECONDS = 10f;
	/** Number of discrete yaw steps when facing the post (API has no turn animation). */
	private static final int TURN_STEPS = 8;
	private static final float TURN_STEP_SECONDS = 0.05f;
	/** Short pause after the last turn step before locking. */
	private static final float LOCK_AFTER_TURN_SECONDS = 0.25f;

	private final Plugin plugin;
	private final RespawnRepository repository;
	/** Resolves the living world NPC for a respawn id (RAM map in RespawnService). */
	private final LongFunction<Optional<Npc>> livingNpcByRespawnId;
	/** Living body global id -> respawn_id (RAM map in RespawnService). */
	private final LongFunction<Optional<Long>> respawnIdByNpcId;

	/** respawnId -> post. Cleared on {@link #disable()}. */
	private final Map<Long, GuardPost> posts = new HashMap<>();
	/** Active walks: respawnId -> watch. Absent after lock is not automatically "at post". */
	private final Map<Long, Watch> watches = new HashMap<>();
	/** Alerted guards; walk/return ticks skip these. */
	private final Set<Long> combat = new HashSet<>();
	/** Walkers already within {@link #NEAR_DIST}; the 0.25s tick iterates only this set. */
	private final Set<Long> nearWatches = new HashSet<>();
	/** Death-timer pending; kept out of walk/return until {@link #onBodyReplaced}. */
	private final Set<Long> pending = new HashSet<>();
	/** Far arrive-poll; running only while {@link #watches} is not empty. */
	private Timer globalTimer;
	/** Fast arrive-poll; running only while {@link #nearWatches} is not empty. */
	private Timer nearTimer;
	/** Slow away-return scan; running only while {@link #posts} is not empty. */
	private Timer returnTimer;
	/** True after {@link #startWalks()} registered this as an event listener. */
	private boolean listening;

	/**
	 * @param plugin               host plugin (enqueue + timers)
	 * @param repository           DB for make/remove guard post
	 * @param livingNpcByRespawnId lookup living body without a full-row DB read
	 * @param respawnIdByNpcId     living body global id -> respawn_id (alert event filter)
	 */
	public GuardService(
			Plugin plugin,
			RespawnRepository repository,
			LongFunction<Optional<Npc>> livingNpcByRespawnId,
			LongFunction<Optional<Long>> respawnIdByNpcId) {
		this.plugin = plugin;
		this.repository = repository;
		this.livingNpcByRespawnId = livingNpcByRespawnId;
		this.respawnIdByNpcId = respawnIdByNpcId;
	}

	/**
	 * Load posts from DB into RAM. Does not start walks.
	 *
	 * @return false if the query failed (logged); RAM is left unchanged
	 */
	public boolean loadPosts() {
		Optional<List<GuardPost>> all = repository.findAllGuardPosts();
		if (all.isEmpty()) {
			System.out.println("[RespawnNpc/Guard] Failed to load guard_posts");
			return false;
		}
		posts.clear();
		for (GuardPost post : all.get()) {
			posts.put(post.respawnId(), post);
		}
		return true;
	}

	/**
	 * Resume each living guard (lock if already at post, else walk).
	 * Skips ids that already have a watch (e.g. settle from a spawn during {@code RespawnService.start}).
	 * Missing bodies (unloaded chunk) are skipped until a later respawn/{@code /respawn-now}.
	 */
	public void startWalks() {
		for (GuardPost post : new ArrayList<>(posts.values())) {
			long respawnId = post.respawnId();
			if (watches.containsKey(respawnId) || combat.contains(respawnId) || pending.contains(respawnId)) {
				continue;
			}
			Optional<Npc> live = livingNpcByRespawnId.apply(respawnId);
			if (live.isEmpty()) {
				continue;
			}
			Npc npc = live.get();
			if (isAtPost(npc.getPosition(), post)) {
				finishArrive(respawnId, npc.getGlobalID(), post);
			} else {
				startWalk(respawnId, npc.getGlobalID());
			}
		}
		startReturnTickIfNeeded();
		if (!listening) {
			plugin.registerEventListener(this);
			listening = true;
		}
		System.out.println("[RespawnNpc/Guard] enabled");
	}

	/**
	 * Stop all ticks, unregister alert listener, kill any turn timers,
	 * clear watches and RAM posts.
	 */
	public void disable() {
		if (listening) {
			plugin.unregisterEventListener(this);
			listening = false;
		}
		stopReturnTick();
		stopNearTick();
		stopGlobalTick();
		for (Watch watch : watches.values()) {
			killTimer(watch);
		}
		watches.clear();
		nearWatches.clear();
		posts.clear();
		combat.clear();
		pending.clear();
	}

	/**
	 * Engine alert state changed. Only guards with a post; non-guards ignored via RAM maps.
	 * {@code None} -> leave combat; any alerted state ({@link Npc#isAlerted()}) -> enter combat.
	 */
	@EventMethod
	public void onNpcAlertChange(NpcAlertChangeEvent event) {
		Npc npc = event.getNpc();
		if (npc == null) {
			return;
		}
		Optional<Long> mapped = respawnIdByNpcId.apply(npc.getGlobalID());
		if (mapped.isEmpty()) {
			return;
		}
		long respawnId = mapped.get();
		if (!posts.containsKey(respawnId) || pending.contains(respawnId)) {
			return;
		}
		if (event.getNewAlertState() == Npc.AlertState.None) {
			leaveCombat(respawnId, null);
		} else {
			enterCombat(respawnId);
		}
	}

	/**
	 * After spawn/replacement: leave combat if needed, then settle+walk when a post exists.
	 *
	 * @param respawnId respawn row id
	 * @param npc       newly spawned body
	 */
	public void onBodyReplaced(long respawnId, Npc npc) {
		leaveCombat(respawnId, npc);
	}

	/**
	 * Death timer started: drop this id from combat/walk until a new body exists.
	 */
	public void onPending(long respawnId) {
		pending.add(respawnId);
		stopWatch(respawnId);
		combat.remove(respawnId);
	}

	/**
	 * Drop runtime watch and RAM post when the respawn entry is removed.
	 * DB cascade for {@code guard_posts} is handled by the repository delete.
	 */
	public void onRespawnRemoved(long respawnId) {
		stopWatch(respawnId);
		combat.remove(respawnId);
		pending.remove(respawnId);
		posts.remove(respawnId);
		if (posts.isEmpty()) {
			stopReturnTick();
		}
	}

	/**
	 * Short status for {@code /respawn-list} / info colouring.
	 *
	 * @return {@code ""} if not a guard; {@code "combat"} if alerted;
	 *         {@code "walking"} if a watch exists; {@code "at post"} if the living body
	 *         is at the post; else {@code "away"}
	 */
	public String statusOf(long respawnId) {
		GuardPost post = posts.get(respawnId);
		if (post == null) {
			return "";
		}
		if (combat.contains(respawnId)) {
			return "combat";
		}
		if (watches.containsKey(respawnId)) {
			return "walking";
		}
		Optional<Npc> live = livingNpcByRespawnId.apply(respawnId);
		if (live.isEmpty()) {
			return "away";
		}
		return isAtPost(live.get().getPosition(), post) ? "at post" : "away";
	}

	/**
	 * Formatted post coordinates for list/info, or empty if no post.
	 *
	 * @return e.g. {@code (x, y, z)} or {@code ""}
	 */
	public String postPosOf(long respawnId) {
		GuardPost post = posts.get(respawnId);
		if (post == null) {
			return "";
		}
		return fmtPos(post.x(), post.y(), post.z());
	}

	/**
	 * {@code /make-guard}: save post at the admin's pose, then arrive or start walking immediately.
	 * Requires a living body for that respawn id.
	 */
	public void makeGuard(Player player, long respawnId) {
		RespawnRepository.FindResult found = repository.find(respawnId);
		if (!found.ok()) {
			commandFail(player, "make-guard", respawnId, "database query failed");
			return;
		}
		if (found.row().isEmpty()) {
			player.sendTextMessage("Respawn #" + respawnId + " not found.");
			return;
		}
		Optional<Npc> liveOpt = livingNpcByRespawnId.apply(respawnId);
		if (liveOpt.isEmpty()) {
			player.sendTextMessage("NPC #" + respawnId + " is not alive; cannot set guard.");
			return;
		}
		Npc live = liveOpt.get();
		Vector3f pos = player.getPosition();
		if (pos == null) {
			player.sendTextMessage("Could not read player position.");
			return;
		}
		float yaw = Pose.lookYaw(player.getViewDirection(), player.getRotation());
		if (!repository.setGuardPost(respawnId, pos.x, pos.y, pos.z, yaw)) {
			commandFail(player, "make-guard", respawnId, "database write failed");
			return;
		}
		stopWatch(respawnId);
		leaveCombat(respawnId, null);
		GuardPost post = new GuardPost(respawnId, pos.x, pos.y, pos.z, yaw);
		posts.put(respawnId, post);
		startReturnTickIfNeeded();
		if (isAtPost(live.getPosition(), post)) {
			finishArrive(respawnId, live.getGlobalID(), post);
		} else {
			startWalk(respawnId, live.getGlobalID());
		}
		player.sendTextMessage("Guard post set (#" + respawnId + ") at "
				+ fmtPos(pos.x, pos.y, pos.z) + ".");
	}

	/**
	 * {@code /guard-remove}: clear DB + RAM post and any active walk; NPC is not moved.
	 */
	public void removeGuard(Player player, long respawnId) {
		if (!posts.containsKey(respawnId)) {
			player.sendTextMessage("Respawn #" + respawnId + " has no guard post.");
			return;
		}
		if (!repository.clearGuardPost(respawnId)) {
			commandFail(player, "guard-remove", respawnId, "database delete failed");
			return;
		}
		stopWatch(respawnId);
		combat.remove(respawnId);
		posts.remove(respawnId);
		if (posts.isEmpty()) {
			stopReturnTick();
		}
		player.sendTextMessage("Guard removed (#" + respawnId + ").");
	}

	/**
	 * Put or replace a walking watch and set when {@link #walkTick} may run.
	 *
	 * @param delaySeconds wait before the first tick (0 = due immediately on next poll / {@link #startWalk})
	 */
	private void scheduleWalk(long respawnId, long npcId, float delaySeconds) {
		if (combat.contains(respawnId)) {
			return;
		}
		Watch watch = putWatch(respawnId, npcId);
		watch.nextDueMs = System.currentTimeMillis() + (long) (delaySeconds * 1000f);
	}

	/**
	 * Begin walk now: schedule with zero delay and run one {@link #walkTick} immediately
	 * (issues {@code moveTo} if not already at post).
	 */
	private void startWalk(long respawnId, long npcId) {
		scheduleWalk(respawnId, npcId, 0f);
		walkTick(respawnId);
	}

	/**
	 * One arrive-poll step: stop if body/post gone; finish arrive if close enough;
	 * otherwise issue or re-issue {@code moveTo}. {@code isAlerted} -> combat instead of walk.
	 * Updates {@link #nearWatches} from the same position read.
	 */
	private void walkTick(long respawnId) {
		if (combat.contains(respawnId)) {
			return;
		}
		Watch watch = watches.get(respawnId);
		if (watch == null) {
			return;
		}
		GuardPost post = posts.get(respawnId);
		Npc live = liveNpc(respawnId, watch);
		if (post == null || live == null) {
			stopWatch(respawnId);
			return;
		}
		Vector3f pos = live.getPosition();
		float distSq = distSqXZ(pos, post);
		if (distSq <= ARRIVE_DIST_SQ) {
			finishArrive(respawnId, live.getGlobalID(), post);
			return;
		}
		if (live.isAlerted()) {
			enterCombat(respawnId);
			return;
		}
		long now = System.currentTimeMillis();
		if (!watch.dispatched) {
			sendToPost(live, post);
			watch.dispatched = true;
			watch.moveIssuedAtMs = now;
		} else if (now - watch.moveIssuedAtMs >= WALK_TIMEOUT_MS) {
			// Timeout is wall-clock since last moveTo, not "no progress". A walking NPC
			// can still get a fresh command. No active-moveTo query yet; a new call is
			// assumed to replace the target.
			sendToPost(live, post);
			watch.moveIssuedAtMs = now;
		}
		if (distSq <= NEAR_DIST_SQ) {
			if (nearWatches.add(respawnId)) {
				startNearTickIfNeeded();
			}
		} else {
			leaveNear(respawnId);
		}
	}

	private void startGlobalTickIfNeeded() {
		if (globalTimer != null && !globalTimer.isKilled()) {
			return;
		}
		globalTimer = new Timer(
				TICK_SECONDS,
				TICK_SECONDS,
				-1,
				() -> plugin.enqueue(this::globalTick));
		globalTimer.start();
	}

	/** Kill and null the far arrive timer. */
	private void stopGlobalTick() {
		if (globalTimer != null && !globalTimer.isKilled()) {
			globalTimer.kill();
		}
		globalTimer = null;
	}

	private void startNearTickIfNeeded() {
		if (nearWatches.isEmpty()) {
			return;
		}
		if (nearTimer != null && !nearTimer.isKilled()) {
			return;
		}
		nearTimer = new Timer(
				NEAR_TICK_SECONDS,
				NEAR_TICK_SECONDS,
				-1,
				() -> plugin.enqueue(this::nearTick));
		nearTimer.start();
	}

	private void stopNearTick() {
		if (nearTimer != null && !nearTimer.isKilled()) {
			nearTimer.kill();
		}
		nearTimer = null;
	}

	private void startReturnTickIfNeeded() {
		if (posts.isEmpty()) {
			return;
		}
		if (returnTimer != null && !returnTimer.isKilled()) {
			return;
		}
		returnTimer = new Timer(
				RETURN_SECONDS,
				RETURN_SECONDS,
				-1,
				() -> plugin.enqueue(this::returnTick));
		returnTimer.start();
	}

	private void stopReturnTick() {
		if (returnTimer != null && !returnTimer.isKilled()) {
			returnTimer.kill();
		}
		returnTimer = null;
	}

	/**
	 * Cancel walk via {@link Npc#cancelMoveTo()}, unlock, drop watch.
	 * Walk/return ticks skip this id until {@link #leaveCombat}.
	 */
	private void enterCombat(long respawnId) {
		if (!combat.add(respawnId)) {
			return;
		}
		Npc live = livingNpcByRespawnId.apply(respawnId).orElse(null);
		if (watches.containsKey(respawnId)) {
			if (live != null) {
				cancelMove(live);
			}
			stopWatch(respawnId);
		} else if (live != null) {
			unlockIfNeeded(live);
		}
	}

	/**
	 * Leave combat and either settle a new body or leave the same body as {@code away}/{@code at post}.
	 * Return tick picks up away guards; event drives this for calm-down.
	 *
	 * @param newBody replacement NPC after spawn, or {@code null} when the same body left combat
	 */
	private void leaveCombat(long respawnId, Npc newBody) {
		combat.remove(respawnId);
		if (newBody != null) {
			pending.remove(respawnId);
			if (!posts.containsKey(respawnId)) {
				stopWatch(respawnId);
				return;
			}
			scheduleWalk(respawnId, newBody.getGlobalID(), SETTLE_SECONDS);
		}
	}

	/**
	 * Every {@value #RETURN_SECONDS}s: living guards that are {@code away} (post, no watch, not at post)
	 * get {@link #startWalk}. Missing/dead bodies and {@code at post} / {@code walking} / {@code combat} are skipped.
	 */
	private void returnTick() {
		if (returnTimer == null) {
			return;
		}
		for (GuardPost post : posts.values()) {
			long respawnId = post.respawnId();
			if (combat.contains(respawnId) || watches.containsKey(respawnId) || pending.contains(respawnId)) {
				continue;
			}
			Optional<Npc> live = livingNpcByRespawnId.apply(respawnId);
			if (live.isEmpty()) {
				continue;
			}
			Npc npc = live.get();
			if (isAtPost(npc.getPosition(), post)) {
				continue;
			}
			if (npc.isAlerted()) {
				enterCombat(respawnId);
				continue;
			}
			startWalk(respawnId, npc.getGlobalID());
		}
	}

	/**
	 * Every {@value #TICK_SECONDS}s: far walk poll for due watches (not mid-turn).
	 * Skips watches with a local turn/lock {@link Watch#timer}.
	 */
	private void globalTick() {
		if (globalTimer == null) {
			return;
		}
		long now = System.currentTimeMillis();
		for (Long respawnId : new ArrayList<>(watches.keySet())) {
			Watch watch = watches.get(respawnId);
			if (watch == null || watch.timer != null || watch.nextDueMs > now
					|| combat.contains(respawnId)) {
				continue;
			}
			walkTick(respawnId);
		}
	}

	/**
	 * Every {@value #NEAR_TICK_SECONDS}s: only ids in {@link #nearWatches}.
	 * Stops itself when that set is empty.
	 */
	private void nearTick() {
		if (nearTimer == null) {
			return;
		}
		long now = System.currentTimeMillis();
		for (Long respawnId : new ArrayList<>(nearWatches)) {
			Watch watch = watches.get(respawnId);
			if (watch == null || watch.timer != null || watch.nextDueMs > now
					|| combat.contains(respawnId)) {
				leaveNear(respawnId);
				continue;
			}
			walkTick(respawnId);
		}
		if (nearWatches.isEmpty()) {
			stopNearTick();
		}
	}

	/**
	 * NPC reached the post: start step-turn toward post yaw, then lock.
	 * Keeps the current watch (or creates one) so turn callbacks can check identity.
	 */
	private void finishArrive(long respawnId, long npcId, GuardPost post) {
		if (combat.contains(respawnId)) {
			return;
		}
		Npc live = World.getNpc(npcId);
		if (live == null || live.isDead()) {
			stopWatch(respawnId);
			return;
		}
		if (live.isAlerted()) {
			enterCombat(respawnId);
			return;
		}
		float fromYaw = 0f;
		Quaternion rot = live.getRotation();
		if (rot != null) {
			fromYaw = rot.getYaw();
		}
		Watch watch = watches.get(respawnId);
		if (watch == null) {
			watch = putWatch(respawnId, npcId);
		} else {
			watch.npcId = npcId;
		}
		startTurn(respawnId, watch, fromYaw, post.yaw());
	}

	/**
	 * Bounded repeating turn timer on the same {@link Watch}, then {@link #scheduleLock}.
	 */
	private void startTurn(long respawnId, Watch watch, float fromYaw, float toYaw) {
		watch.turnFromYaw = fromYaw;
		watch.turnToYaw = toYaw;
		watch.turnStep = 0;
		killTimer(watch);
		Watch captured = watch;
		Timer turn = new Timer(
				TURN_STEP_SECONDS,
				TURN_STEP_SECONDS,
				TURN_STEPS - 1,
				() -> plugin.enqueue(() -> turnTick(respawnId, captured)));
		watch.timer = turn;
		turn.start();
	}

	private void turnTick(long respawnId, Watch watch) {
		if (watches.get(respawnId) != watch) {
			return;
		}
		Npc live = World.getNpc(watch.npcId);
		if (live == null || live.isDead()) {
			stopWatch(respawnId);
			return;
		}
		watch.turnStep++;
		if (watch.turnStep > TURN_STEPS) {
			return;
		}
		float t = watch.turnStep / (float) TURN_STEPS;
		Pose.faceYaw(live, lerpYaw(watch.turnFromYaw, watch.turnToYaw, t));
		if (watch.turnStep >= TURN_STEPS) {
			scheduleLock(respawnId, watch);
		}
	}

	private void scheduleLock(long respawnId, Watch watch) {
		killTimer(watch);
		Watch captured = watch;
		Timer lockDelay = new Timer(1f, LOCK_AFTER_TURN_SECONDS, 0, () -> plugin.enqueue(() -> {
			if (watches.get(respawnId) != captured) {
				return;
			}
			Npc still = World.getNpc(captured.npcId);
			GuardPost post = posts.get(respawnId);
			if (still == null || still.isDead() || post == null) {
				stopWatch(respawnId);
				return;
			}
			if (still.isAlerted()) {
				enterCombat(respawnId);
				return;
			}
			if (!isAtPost(still.getPosition(), post)) {
				startWalk(respawnId, still.getGlobalID());
				return;
			}
			still.setLocked(true);
			// set the position to the post position after lock because it fixes the visual position glitch
			still.setPosition(new Vector3f(post.x(), post.y(), post.z()));
			stopWatch(respawnId);
		}));
		watch.timer = lockDelay;
		lockDelay.start();
	}

	/**
	 * Shortest-path yaw interpolation in degrees.
	 *
	 * @param t blend 0..1
	 */
	private static float lerpYaw(float from, float to, float t) {
		float delta = to - from;
		while (delta > 180f) {
			delta -= 360f;
		}
		while (delta < -180f) {
			delta += 360f;
		}
		return from + delta * t;
	}

	/**
	 * Living NPC for this watch: prefer {@link Watch#npcId}, rebound via {@link #livingNpcByRespawnId} if gone.
	 *
	 * @return live NPC or null if missing/dead
	 */
	private Npc liveNpc(long respawnId, Watch watch) {
		Npc live = World.getNpc(watch.npcId);
		if (live != null && !live.isDead()) {
			return live;
		}
		Optional<Npc> rebound = livingNpcByRespawnId.apply(respawnId);
		if (rebound.isEmpty()) {
			return null;
		}
		watch.npcId = rebound.get().getGlobalID();
		return rebound.get();
	}

	/**
	 * Insert a fresh watch, killing any previous local timer for this respawn id.
	 * Resets {@link Watch#dispatched} and {@link Watch#nextDueMs} to defaults (0).
	 */
	private Watch putWatch(long respawnId, long npcId) {
		Watch existing = watches.get(respawnId);
		if (existing != null) {
			killTimer(existing);
		}
		Watch watch = new Watch(npcId);
		watches.put(respawnId, watch);
		startGlobalTickIfNeeded();
		return watch;
	}

	/** Remove watch and kill its one-shot turn/lock timer if any. */
	private void stopWatch(long respawnId) {
		Watch watch = watches.remove(respawnId);
		killTimer(watch);
		nearWatches.remove(respawnId);
		if (watches.isEmpty()) {
			stopGlobalTick();
			stopNearTick();
		} else if (nearWatches.isEmpty()) {
			stopNearTick();
		}
	}

	private void leaveNear(long respawnId) {
		nearWatches.remove(respawnId);
		if (nearWatches.isEmpty()) {
			stopNearTick();
		}
	}

	/** Safe-kill {@link Watch#timer} if present. */
	private static void killTimer(Watch watch) {
		if (watch == null || watch.timer == null) {
			return;
		}
		if (!watch.timer.isKilled()) {
			watch.timer.kill();
		}
		watch.timer = null;
	}

	/**
	 * Unlock and un-static if needed, then {@link Npc#moveTo} the post xyz.
	 * Does not change rotation; facing is applied on arrive.
	 * <p>
	 * Re-issue after {@link #WALK_TIMEOUT_SECONDS} assumes a new {@code moveTo} replaces the
	 * previous target. No active-moveTo query yet; if the engine later reports progress,
	 * couple retry to stalled movement instead of wall-clock since the last command.
	 */
	private static void sendToPost(Npc npc, GuardPost post) {
		if (npc == null || post == null) {
			return;
		}
		unlockIfNeeded(npc);
		npc.moveTo(new Vector3f(post.x(), post.y(), post.z()));
	}

	private static void unlockIfNeeded(Npc npc) {
		if (npc.isLocked()) {
			npc.setLocked(false);
		}
		if (npc.isStatic()) {
			npc.setStatic(false);
		}
	}

	/**
	 * Drop pending {@code moveTo} so combat behaviour can take over immediately.
	 * Unlock first: a locked body would otherwise stay glued to the post.
	 */
	private static void cancelMove(Npc npc) {
		unlockIfNeeded(npc);
		npc.cancelMoveTo();
	}

	/** Squared horizontal (xz) distance to the post, or +inf if position missing. */
	private static float distSqXZ(Vector3f pos, GuardPost post) {
		if (pos == null) {
			return Float.POSITIVE_INFINITY;
		}
		float dx = pos.x - post.x();
		float dz = pos.z - post.z();
		return dx * dx + dz * dz;
	}

	/**
	 * True if horizontal (xz) distance to the post is within {@link #ARRIVE_DIST}.
	 * Uses squared distance (no sqrt).
	 */
	private static boolean isAtPost(Vector3f pos, GuardPost post) {
		return distSqXZ(pos, post) <= ARRIVE_DIST_SQ;
	}

	/** US-locale {@code (x, y, z)} with one decimal for chat. */
	private static String fmtPos(float x, float y, float z) {
		return String.format(Locale.US, "(%.1f, %.1f, %.1f)", x, y, z);
	}

	private static void commandFail(Player player, String operation, long respawnId, String detail) {
		player.sendTextMessage("<color=#ff6666>Failed:</color> " + operation
				+ " (#" + respawnId + ")\n  <color=#aaaaaa>" + detail + "</color>");
	}

	/**
	 * {@code /respawn-list timer}: which guard ticks are running and which respawn ids they cover.
	 */
	public void listTimers(Player player) {
		StringBuilder out = new StringBuilder();
		out.append("<color=#aaaaaa>Guard timers</color>");
		out.append('\n').append(timerLine(
				"return",
				RETURN_SECONDS,
				isRunning(returnTimer),
				"posts=" + posts.size()));
		out.append('\n').append("  <color=#ffffff>" + padRight("combat", 10) + "</color> "
				+ (combat.isEmpty()
						? "<color=#888888>off</color>"
						: "<color=#66ff88>ON</color>")
				+ "  <color=#cccccc>" + formatIds(combat) + "</color>");
		out.append('\n').append(timerLine(
				"walk far",
				TICK_SECONDS,
				isRunning(globalTimer),
				formatIds(watches.keySet())));
		out.append('\n').append(timerLine(
				"walk near",
				NEAR_TICK_SECONDS,
				isRunning(nearTimer),
				formatIds(nearWatches)));
		player.sendTextMessage(out.toString());
	}

	private static boolean isRunning(Timer timer) {
		return timer != null && !timer.isKilled();
	}

	private static String formatIds(Iterable<Long> ids) {
		List<Long> sorted = new ArrayList<>();
		for (Long id : ids) {
			if (id != null) {
				sorted.add(id);
			}
		}
		if (sorted.isEmpty()) {
			return "-";
		}
		sorted.sort(Long::compareTo);
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < sorted.size(); i++) {
			if (i > 0) {
				sb.append(' ');
			}
			sb.append('#').append(sorted.get(i));
		}
		return sb.toString();
	}

	private static String timerLine(String name, float seconds, boolean on, String detail) {
		String state = on
				? "<color=#66ff88>ON</color>"
				: "<color=#888888>off</color>";
		String interval = String.format(Locale.US, "%gs", seconds);
		String body = (detail == null || detail.isBlank() || "-".equals(detail))
				? ""
				: "  <color=#cccccc>" + detail + "</color>";
		return "  <color=#ffffff>" + padRight(name, 10) + "</color> "
				+ state + "  <color=#aaaaaa>" + padLeft(interval, 5) + "</color>" + body;
	}

	private static String padRight(String s, int width) {
		if (s.length() >= width) {
			return s;
		}
		return s + " ".repeat(width - s.length());
	}

	private static String padLeft(String s, int width) {
		if (s.length() >= width) {
			return s;
		}
		return " ".repeat(width - s.length()) + s;
	}

	/**
	 * Per-guard walk state while not yet locked at post.
	 * Presence in {@link #watches} means status {@code walking}.
	 */
	private static final class Watch {
		/** Current body global id (updated on rebound). */
		long npcId;
		/** True after {@link #sendToPost} was issued at least once for this walk. */
		boolean dispatched;
		/** Wall-clock ms of the last {@link #sendToPost} (timeout / re-issue). */
		long moveIssuedAtMs;
		/** Earliest wall-clock ms when {@link #walkTick} may run (settle / due). */
		long nextDueMs;
		/** Turn or lock-delay timer; when set, far/near ticks skip this watch. */
		Timer timer;
		int turnStep;
		float turnFromYaw;
		float turnToYaw;

		Watch(long npcId) {
			this.npcId = npcId;
		}
	}
}
