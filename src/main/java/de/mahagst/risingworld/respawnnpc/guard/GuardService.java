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
import net.risingworld.api.utils.Vector3f;

/**
 * Guard posts and return-to-post. Hot path stays in RAM;
 * DB only on load / make / remove.
 * <p>
 * After spawn: settle, {@code moveTo}, poll distance while a watch exists.
 * Within {@link #ARRIVE_DIST}: face post yaw, snap, lock. Re-issue {@code moveTo}
 * after {@link #WALK_TIMEOUT_SECONDS} if still short. Combat is
 * {@link NpcAlertChangeEvent} only ({@code cancelMoveTo}, unlock; on calm, resume).
 */
public final class GuardService implements Listener {
	/** Wait after spawn before the first {@code moveTo}. */
	private static final float SETTLE_SECONDS = 2f;
	/** XZ arrive distance (world units). Engine moveTo often overshoots tighter values. */
	private static final float ARRIVE_DIST = 0.5f;
	private static final float ARRIVE_DIST_SQ = ARRIVE_DIST * ARRIVE_DIST;
	/** Arrive poll while any watch exists. */
	private static final float TICK_SECONDS = 0.5f;
	/** Re-issue {@code moveTo} if still not arrived (wall-clock since last issue). */
	private static final float WALK_TIMEOUT_SECONDS = 30f;
	private static final long WALK_TIMEOUT_MS = (long) (WALK_TIMEOUT_SECONDS * 1000f);

	private final Plugin plugin;
	private final RespawnRepository repository;
	private final LongFunction<Optional<Npc>> livingNpcByRespawnId;
	private final LongFunction<Optional<Long>> respawnIdByNpcId;

	private final Map<Long, GuardPost> posts = new HashMap<>();
	/** Active walks: presence means status {@code walking}. */
	private final Map<Long, Watch> watches = new HashMap<>();
	private final Set<Long> combat = new HashSet<>();
	/** Death timer running; no walk until a new body. */
	private final Set<Long> pending = new HashSet<>();
	private Timer walkTimer;
	private boolean listening;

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

	/** Load posts into RAM. Does not start walks. */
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
	 * Resume living guards (lock if at post, else walk).
	 * Skips ids that already have a watch, combat, or pending.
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
				lockAtPost(respawnId, npc, post);
			} else {
				startWalk(respawnId, npc.getGlobalID());
			}
		}
		if (!listening) {
			plugin.registerEventListener(this);
			listening = true;
		}
		System.out.println("[RespawnNpc/Guard] enabled");
	}

	/** Stop poll, unregister listener, clear RAM. */
	public void disable() {
		if (listening) {
			plugin.unregisterEventListener(this);
			listening = false;
		}
		stopWalkTimer();
		watches.clear();
		posts.clear();
		combat.clear();
		pending.clear();
	}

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

	/** After spawn/replacement: settle+walk when a post exists. */
	public void onBodyReplaced(long respawnId, Npc npc) {
		leaveCombat(respawnId, npc);
	}

	/** Death timer started: drop combat/walk until a new body. */
	public void onPending(long respawnId) {
		pending.add(respawnId);
		stopWatch(respawnId);
		combat.remove(respawnId);
	}

	/** Drop watch and RAM post; DB cascade is handled by the repository. */
	public void onRespawnRemoved(long respawnId) {
		stopWatch(respawnId);
		combat.remove(respawnId);
		pending.remove(respawnId);
		posts.remove(respawnId);
	}

	/**
	 * @return {@code ""} if not a guard; {@code combat} / {@code walking} / {@code at post};
	 *         else {@code away}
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

	/** Post coords for list/info, or empty. */
	public String postPosOf(long respawnId) {
		GuardPost post = posts.get(respawnId);
		if (post == null) {
			return "";
		}
		return fmtPos(post.x(), post.y(), post.z());
	}

	/** {@code /make-guard}: save post at admin pose, then lock or walk. */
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
		if (isAtPost(live.getPosition(), post)) {
			lockAtPost(respawnId, live, post);
		} else {
			startWalk(respawnId, live.getGlobalID());
		}
		player.sendTextMessage("Guard post set (#" + respawnId + ") at "
				+ fmtPos(pos.x, pos.y, pos.z) + ".");
	}

	/** {@code /guard-remove}: clear DB + RAM post; NPC is not moved. */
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
		player.sendTextMessage("Guard removed (#" + respawnId + ").");
	}

	private void scheduleWalk(long respawnId, long npcId, float delaySeconds) {
		if (combat.contains(respawnId)) {
			return;
		}
		Watch watch = putWatch(respawnId, npcId);
		watch.nextDueMs = System.currentTimeMillis() + (long) (delaySeconds * 1000f);
	}

	private void startWalk(long respawnId, long npcId) {
		scheduleWalk(respawnId, npcId, 0f);
		walkTick(respawnId);
	}

	/**
	 * One poll step: lock if close enough, else issue / re-issue {@code moveTo}.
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
		if (distSqXZ(pos, post) <= ARRIVE_DIST_SQ) {
			lockAtPost(respawnId, live, post);
			return;
		}
		long now = System.currentTimeMillis();
		if (!watch.dispatched || now - watch.moveIssuedAtMs >= WALK_TIMEOUT_MS) {
			sendToPost(live, post);
			watch.dispatched = true;
			watch.moveIssuedAtMs = now;
		}
	}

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
	 * @param newBody replacement after spawn, or {@code null} when the same body left combat
	 */
	private void leaveCombat(long respawnId, Npc newBody) {
		boolean wasCombat = combat.remove(respawnId);
		if (newBody != null) {
			pending.remove(respawnId);
			if (!posts.containsKey(respawnId)) {
				stopWatch(respawnId);
				return;
			}
			scheduleWalk(respawnId, newBody.getGlobalID(), SETTLE_SECONDS);
			return;
		}
		if (!wasCombat || pending.contains(respawnId)) {
			return;
		}
		GuardPost post = posts.get(respawnId);
		if (post == null) {
			return;
		}
		Optional<Npc> live = livingNpcByRespawnId.apply(respawnId);
		if (live.isEmpty()) {
			return;
		}
		Npc npc = live.get();
		if (isAtPost(npc.getPosition(), post)) {
			lockAtPost(respawnId, npc, post);
		} else {
			startWalk(respawnId, npc.getGlobalID());
		}
	}

	private void walkPoll() {
		if (walkTimer == null) {
			return;
		}
		long now = System.currentTimeMillis();
		for (Long respawnId : new ArrayList<>(watches.keySet())) {
			Watch watch = watches.get(respawnId);
			if (watch == null || watch.nextDueMs > now || combat.contains(respawnId)) {
				continue;
			}
			walkTick(respawnId);
		}
	}

	/** Face yaw, snap, lock, drop watch. */
	private void lockAtPost(long respawnId, Npc npc, GuardPost post) {
		if (combat.contains(respawnId)) {
			return;
		}
		if (npc == null || npc.isDead()) {
			stopWatch(respawnId);
			return;
		}
		unlockIfNeeded(npc);
		Pose.faceYaw(npc, post.yaw());
		npc.setLocked(true);
		// Snap after lock -- fixes the visual position glitch at the post.
		npc.setPosition(new Vector3f(post.x(), post.y(), post.z()));
		stopWatch(respawnId);
	}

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

	private Watch putWatch(long respawnId, long npcId) {
		Watch watch = new Watch(npcId);
		watches.put(respawnId, watch);
		startWalkTimerIfNeeded();
		return watch;
	}

	private void stopWatch(long respawnId) {
		watches.remove(respawnId);
		if (watches.isEmpty()) {
			stopWalkTimer();
		}
	}

	private void startWalkTimerIfNeeded() {
		if (walkTimer != null && !walkTimer.isKilled()) {
			return;
		}
		walkTimer = new Timer(TICK_SECONDS, TICK_SECONDS, -1, () -> plugin.enqueue(this::walkPoll));
		walkTimer.start();
	}

	private void stopWalkTimer() {
		if (walkTimer != null && !walkTimer.isKilled()) {
			walkTimer.kill();
		}
		walkTimer = null;
	}

	private static void sendToPost(Npc npc, GuardPost post) {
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

	private static void cancelMove(Npc npc) {
		unlockIfNeeded(npc);
		npc.cancelMoveTo();
	}

	private static float distSqXZ(Vector3f pos, GuardPost post) {
		if (pos == null) {
			return Float.POSITIVE_INFINITY;
		}
		float dx = pos.x - post.x();
		float dz = pos.z - post.z();
		return dx * dx + dz * dz;
	}

	private static boolean isAtPost(Vector3f pos, GuardPost post) {
		return distSqXZ(pos, post) <= ARRIVE_DIST_SQ;
	}

	private static String fmtPos(float x, float y, float z) {
		return String.format(Locale.US, "(%.1f, %.1f, %.1f)", x, y, z);
	}

	private static void commandFail(Player player, String operation, long respawnId, String detail) {
		player.sendTextMessage("<color=#ff6666>Failed:</color> " + operation
				+ " (#" + respawnId + ")\n  <color=#aaaaaa>" + detail + "</color>");
	}

	/** {@code /respawn-list timer}: combat set and active walk watches. */
	public void listTimers(Player player) {
		boolean walkOn = walkTimer != null && !walkTimer.isKilled();
		StringBuilder out = new StringBuilder();
		out.append("<color=#aaaaaa>Guard timers</color>");
		out.append('\n').append("  <color=#ffffff>combat</color>  "
				+ (combat.isEmpty() ? "<color=#888888>off</color>" : "<color=#66ff88>ON</color>")
				+ "  <color=#cccccc>" + formatIds(combat) + "</color>");
		out.append('\n').append("  <color=#ffffff>walk</color>    "
				+ (walkOn ? "<color=#66ff88>ON</color>" : "<color=#888888>off</color>")
				+ "  <color=#aaaaaa>" + TICK_SECONDS + "s</color>"
				+ "  <color=#cccccc>" + formatIds(watches.keySet()) + "</color>");
		player.sendTextMessage(out.toString());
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

	private static final class Watch {
		long npcId;
		boolean dispatched;
		long moveIssuedAtMs;
		/** Earliest wall-clock ms when {@link #walkTick} may run (settle). */
		long nextDueMs;

		Watch(long npcId) {
			this.npcId = npcId;
		}
	}
}
