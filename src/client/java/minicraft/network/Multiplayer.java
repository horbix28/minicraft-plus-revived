package minicraft.network;

import minicraft.entity.mob.Player;
import minicraft.core.Game;
import minicraft.core.io.Localization;
import minicraft.entity.Entity;
import minicraft.entity.furniture.Chest;
import minicraft.level.Level;
import minicraft.saveload.Save;
import minicraft.screen.Display;
import minicraft.screen.MultiplayerDisplay;
import minicraft.screen.SignDisplay;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Entry point of the LAN / direct-IP multiplayer mode.
 * <p>
 * A game is either offline, the host ({@link MultiplayerServer}, the world owner) or a client
 * ({@link MultiplayerClient}). The static hooks in this class are called from the game code and do
 * nothing while offline, so single player behaves exactly as before.
 */
public final class Multiplayer {
	private Multiplayer() {
	}

	@Nullable
	private static MultiplayerServer server;
	@Nullable
	private static MultiplayerClient client;

	/** Set on the host while an action of a remote player is executed. */
	@Nullable
	static MultiplayerServer.Session executingFor = null;

	public static boolean isHost() {
		return server != null && server.isRunning();
	}

	public static boolean isClient() {
		return client != null;
	}

	public static boolean isOnline() {
		return isHost() || isClient();
	}

	@Nullable
	public static MultiplayerServer getServer() {
		return server;
	}

	@Nullable
	public static MultiplayerClient getClient() {
		return client;
	}

	public static void startServer(int port, String password) throws IOException {
		stopServer();
		MultiplayerServer s = new MultiplayerServer(port, password);
		s.start();
		server = s;
	}

	public static void stopServer() {
		if (server != null) {
			server.stop();
			server = null;
		}
	}

	static void setClient(@Nullable MultiplayerClient c) {
		client = c;
	}

	/** Leaves any multiplayer session. Called when the world is exited. */
	public static void shutdown() {
		stopServer();
		if (client != null) {
			client.disconnect();
			client = null;
		}
	}

	// ---------------------------------------------------------------------------------------------
	// Identity

	public static String getUsername() {
		String name = MultiplayerDisplay.savedUsername;
		return name == null || name.trim().isEmpty() ? "Player" : name.trim();
	}

	/** A random id identifying this game installation on hosts, so players keep their inventory. */
	public static String getUUID() {
		if (MultiplayerDisplay.savedUUID == null || MultiplayerDisplay.savedUUID.isEmpty()) {
			MultiplayerDisplay.savedUUID = UUID.randomUUID().toString();
			new Save(); // Persist it in the preferences.
		}
		return MultiplayerDisplay.savedUUID;
	}

	static String format(String key, Object... args) {
		return Localization.getLocalized(key, args);
	}

	// ---------------------------------------------------------------------------------------------
	// Game loop hooks

	public static void tickStart() {
		if (server != null) server.tick();
		if (client != null) client.tick();
	}

	public static void tickEnd(@Nullable Level hostLevel, boolean hostLevelTicked) {
		if (server != null) {
			server.tickRemoteLevels(hostLevel, hostLevelTicked);
			server.postTick();
		}
		if (client != null) client.postTick();
	}

	// ---------------------------------------------------------------------------------------------
	// World hooks

	public static void onTileChanged(Level level, int x, int y) {
		if (server != null) server.onTileChanged(level, x, y);
	}

	/** Called when a sign was edited or removed locally. */
	public static void onSignChanged(int depth, int x, int y, @Nullable List<String> lines) {
		if (server != null) server.onSignChanged(depth, x, y, lines, null);
		if (client != null && lines != null) client.sendSign(depth, x, y, lines);
	}

	/** Called when the contents of a chest were changed locally through a menu. */
	public static void onChestChanged(Chest chest) {
		if (server != null) server.onChestChanged(chest, null);
		if (client != null) client.sendChest(chest);
	}

	public static void onNotifyAll(String key) {
		if (server != null) server.notifyAll(key);
	}

	/** Called on a client when the local player walks into an entity. */
	public static void onLocalTouch(Entity e) {
		if (client != null) client.sendTouch(e);
	}

	/** Called after the host saved the world; saves the connected players as well. */
	public static void onWorldSaved() {
		if (server != null) server.saveAllPlayers();
	}

	// ---------------------------------------------------------------------------------------------
	// Redirection of effects that happen while the host executes an action of a remote player.

	/** Sounds are heard by players on the same level within about this distance (in pixels). */
	private static final int HEARING_RANGE_X = 24 * 16, HEARING_RANGE_Y = 18 * 16;

	// Where the sounds played right now come from (on the host), e.g. the entity being ticked.
	@Nullable
	private static Level soundLevel = null;
	private static int soundX, soundY;

	/** Sets the origin of sounds played until {@link #clearSoundSource()} is called. */
	public static void setSoundSource(Level level, int x, int y) {
		soundLevel = level;
		soundX = x;
		soundY = y;
	}

	public static void clearSoundSource() {
		soundLevel = null;
	}

	static boolean inHearingRange(Level level, int x, int y, @Nullable Level otherLevel, int otherX, int otherY) {
		return level == otherLevel && Math.abs(x - otherX) <= HEARING_RANGE_X && Math.abs(y - otherY) <= HEARING_RANGE_Y;
	}

	/**
	 * On the host, world sounds are positional: they are sent to every player near their origin,
	 * and only played here if the host is near as well.
	 * @return true if the sound must not be played on this game.
	 */
	public static boolean redirectSound(String key) {
		if (server == null || !server.isRunning()) return false;

		Level level;
		int x, y;
		if (executingFor != null && executingFor.player != null) {
			// Caused by a remote player's action.
			level = executingFor.player.getLevel();
			x = executingFor.player.x;
			y = executingFor.player.y;
			if (level == null) {
				executingFor.sendSound(key);
				return true;
			}
		} else if (soundLevel != null) {
			level = soundLevel;
			x = soundX;
			y = soundY;
		} else if (Game.getDisplay() == null && Game.player != null && Game.player.getLevel() != null) {
			// Caused by the host's own player.
			level = Game.player.getLevel();
			x = Game.player.x;
			y = Game.player.y;
		} else
			return false; // Menu sounds etc. are only for the host.

		server.sendSoundNear(key, level, x, y);
		Player host = Game.player;
		return host == null || host.isRemoved() || !inHearingRange(level, x, y, host.getLevel(), host.x, host.y);
	}

	/** @return true if the notification was sent to a remote player instead of being shown here. */
	public static boolean redirectNotification(String message) {
		if (executingFor == null) return false;
		executingFor.sendNotification(message);
		return true;
	}

	/** @return true if the achievement belongs to a remote player. */
	public static boolean redirectAchievement(String id) {
		if (executingFor == null) return false;
		executingFor.sendAchievement(id);
		return true;
	}

	/** Advancements and quests are tracked by each game for its own player only. */
	public static boolean suppressAdvancements() {
		return executingFor != null;
	}

	/** @return true if the display must not be opened on this game, because it belongs to a remote player. */
	public static boolean redirectDisplay(Display display) {
		if (executingFor == null) return false;
		if (display instanceof SignDisplay) {
			SignDisplay sign = (SignDisplay) display;
			executingFor.sendOpenSign(sign.getLevelDepth(), sign.getX(), sign.getY());
		}
		return true;
	}

	/** A notification list that forwards notifications created for remote players to them. */
	public static class NotificationList extends ArrayList<String> {
		@Override
		public boolean add(String s) {
			if (redirectNotification(s)) return true;
			return super.add(s);
		}
	}
}
