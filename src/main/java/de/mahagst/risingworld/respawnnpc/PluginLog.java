package de.mahagst.risingworld.respawnnpc;

/**
 * Shared debug / info stdout for Pearl digs. Flip {@link #DEBUG} off when the sea is calm again.
 */
public final class PluginLog {
	/** When true, every interesting plugin step is printed. */
	public static final boolean DEBUG = true;

	private PluginLog() {
	}

	public static void guard(String message) {
		if (!DEBUG) {
			return;
		}
		System.out.println("[RespawnNpc/Guard] " + message);
	}

	public static void respawn(String message) {
		if (!DEBUG) {
			return;
		}
		System.out.println("[RespawnNpc] " + message);
	}
}
