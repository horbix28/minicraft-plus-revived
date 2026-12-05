package minicraft.network;

import minicraft.core.Game;
import minicraft.core.Updater;
import minicraft.core.World;
import minicraft.core.io.Settings;
import minicraft.entity.Direction;
import minicraft.entity.Entity;
import minicraft.entity.furniture.Chest;
import minicraft.entity.furniture.Composter;
import minicraft.entity.furniture.DeathChest;
import minicraft.entity.mob.AirWizard;
import minicraft.entity.mob.ObsidianKnight;
import minicraft.entity.mob.Player;
import minicraft.entity.mob.RemotePlayer;
import minicraft.entity.particle.FireParticle;
import minicraft.entity.particle.Particle;
import minicraft.entity.particle.SmashParticle;
import minicraft.entity.particle.TextParticle;
import minicraft.gfx.Point;
import minicraft.item.Inventory;
import minicraft.item.Item;
import minicraft.item.Items;
import minicraft.item.StackableItem;
import minicraft.level.Level;
import minicraft.level.tile.entity.SignTileEntity;
import minicraft.saveload.Save;
import minicraft.screen.ContainerDisplay;
import minicraft.screen.Display;
import minicraft.screen.SignDisplay;
import minicraft.screen.WorldSelectDisplay;
import minicraft.util.Logging;
import org.jetbrains.annotations.Nullable;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The host side of a multiplayer game. The host's world is authoritative; every connected
 * client is represented by a {@link RemotePlayer} in that world.
 * <p>
 * All public methods except {@link #start()} must be called from the game thread.
 */
public class MultiplayerServer {
	public static final int DEFAULT_PORT = 4225;
	public static final int MAX_PLAYERS = 8;

	/** Entities further away than this (in pixels) from a client's player are not synchronized to it. */
	private static final int TRACK_RANGE_X = 24 * 16, TRACK_RANGE_Y = 18 * 16;
	private static final byte[] UNSUPPORTED = new byte[0];

	private final int port;
	private final String password;
	private ServerSocket serverSocket;
	private volatile boolean running = false;

	private final ConcurrentLinkedQueue<NetConnection> newConnections = new ConcurrentLinkedQueue<>();
	private final List<Session> sessions = new ArrayList<>();
	private int tickCounter = 0;

	public MultiplayerServer(int port, String password) {
		this.port = port;
		this.password = password == null ? "" : password;
	}

	public void start() throws IOException {
		serverSocket = new ServerSocket(port);
		running = true;
		Thread acceptThread = new Thread(() -> {
			while (running) {
				try {
					Socket socket = serverSocket.accept();
					NetConnection conn = new NetConnection(socket);
					conn.start();
					newConnections.add(conn);
					Logging.NETWORK.info("Incoming connection from {}", conn.getAddress());
				} catch (SocketException e) {
					break; // Server socket closed.
				} catch (IOException e) {
					Logging.NETWORK.warn("Failed to accept connection: {}", e.getMessage());
				}
			}
		}, "Minicraft Server Accept");
		acceptThread.setDaemon(true);
		acceptThread.start();
		Logging.NETWORK.info("Multiplayer server started on port {}", port);
	}

	public boolean isRunning() {
		return running;
	}

	public int getPort() {
		return port;
	}

	public boolean hasPassword() {
		return !password.isEmpty();
	}

	public List<String> getPlayerNames() {
		List<String> names = new ArrayList<>();
		for (Session s : sessions)
			if (s.player != null) names.add(s.name);
		return names;
	}

	public int getPlayerCount() {
		return getPlayerNames().size();
	}

	public void stop() {
		if (!running) return;
		running = false;
		saveAllPlayers();
		for (Session s : sessions) {
			s.sendDisconnect("minicraft.network.server_closed");
			s.removePlayer();
		}
		sessions.clear();
		try {
			serverSocket.close();
		} catch (IOException ignored) {
		}
		NetConnection pending;
		while ((pending = newConnections.poll()) != null)
			pending.close("minicraft.network.server_closed");
		Logging.NETWORK.info("Multiplayer server stopped.");
	}

	// ---------------------------------------------------------------------------------------------
	// Tick handling

	/** Called at the start of every game tick: handles connections and incoming packets. */
	public void tick() {
		NetConnection conn;
		while ((conn = newConnections.poll()) != null)
			sessions.add(new Session(conn));

		for (Iterator<Session> it = sessions.iterator(); it.hasNext(); ) {
			Session s = it.next();
			Packet packet;
			int handled = 0;
			while (handled++ < 500 && (packet = s.conn.poll()) != null) {
				try {
					s.handle(packet);
				} catch (IOException | RuntimeException e) {
					Logging.NETWORK.error(e, "Invalid packet {} from {}", packet.type, s);
					s.sendDisconnect("minicraft.network.protocol_error");
				}
			}

			if (s.conn.isClosed()) {
				it.remove();
				s.onDisconnected();
			}
		}
	}

	/**
	 * Ticks levels that remote players are on and that wouldn't be ticked otherwise.
	 * @param hostLevel The level the host is on, which is ticked by the normal game loop.
	 */
	public void tickRemoteLevels(@Nullable Level hostLevel, boolean hostLevelTicked) {
		Set<Level> toTick = new HashSet<>();
		for (Session s : sessions) {
			if (s.player != null && s.player.getLevel() != null)
				toTick.add(s.player.getLevel());
		}
		if (hostLevelTicked) toTick.remove(hostLevel);
		for (Level level : toTick)
			level.tick(true);
	}

	/** Called at the end of every game tick: sends the world state to the clients. */
	public void postTick() {
		tickCounter++;
		for (Session s : sessions) {
			if (s.player == null) continue;
			s.syncEntities();
			if (tickCounter % 20 == 0) s.sendTime();
		}
	}

	// ---------------------------------------------------------------------------------------------
	// World change broadcasts

	public void onTileChanged(Level level, int x, int y) {
		if (sessions.isEmpty()) return;
		int idx = World.lvlIdx(level.depth);
		if (World.levels[idx] != level) return; // Level isn't part of the world (yet).
		Packet.Builder p = new Packet.Builder(Packet.TILE);
		try {
			p.writeByte(idx);
			p.writeShort(x);
			p.writeShort(y);
			p.writeShort(level.tiles[x + y * level.w]);
			p.writeShort(level.data[x + y * level.w]);
		} catch (IOException ignored) {
		}
		broadcast(p, null);
	}

	public void onSignChanged(int depth, int x, int y, @Nullable List<String> lines, @Nullable Session except) {
		Packet.Builder p = new Packet.Builder(Packet.SIGN_UPDATE);
		try {
			writeSign(p, depth, x, y, lines);
		} catch (IOException ignored) {
		}
		broadcast(p, except);
	}

	public void onChestChanged(Chest chest, @Nullable Session except) {
		for (Session s : sessions) {
			if (s == except || s.player == null || !s.known.containsKey(chest.eid)) continue;
			s.sendChestContent(chest);
		}
	}

	/** Sends a sound to all players that are near its origin. */
	void sendSoundNear(String key, Level level, int x, int y) {
		for (Session s : sessions) {
			if (s.player == null || !s.alive) continue;
			if (Multiplayer.inHearingRange(level, x, y, World.levels[s.levelIdx], s.player.x, s.player.y))
				s.sendSound(key);
		}
	}

	public void notifyAll(String key) {
		Packet.Builder p = new Packet.Builder(Packet.NOTIFY);
		try {
			p.writeBoolean(true);
			p.writeUTF(key);
		} catch (IOException ignored) {
		}
		broadcast(p, null);
	}

	private void broadcast(Packet.Builder p, @Nullable Session except) {
		for (Session s : sessions)
			if (s != except && s.player != null) s.conn.send(p);
	}

	private static void writeSign(Packet.Builder p, int depth, int x, int y, @Nullable List<String> lines) throws IOException {
		p.writeInt(depth);
		p.writeShort(x);
		p.writeShort(y);
		if (lines == null) {
			p.writeByte(-1);
		} else {
			p.writeByte(lines.size());
			for (String line : lines) p.writeUTF(line);
		}
	}

	// ---------------------------------------------------------------------------------------------
	// Player persistence

	private static File getPlayerDir() {
		return new File(Game.gameDir + "/saves/" + WorldSelectDisplay.getWorldName() + "/multiplayer/");
	}

	private static File getPlayerFile(String uuid) {
		return new File(getPlayerDir(), uuid.replaceAll("[^A-Za-z0-9-]", "") + ".json");
	}

	/** Writes the data of all connected players into the world save. */
	public void saveAllPlayers() {
		for (Session s : sessions)
			s.savePlayerData();
	}

	// ---------------------------------------------------------------------------------------------

	private static String itemKey(Item item) {
		return item instanceof StackableItem ? item.getName() : item.getData();
	}

	private static Map<String, Integer> countItems(@Nullable Item active, Inventory inv) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		List<Item> items = new ArrayList<>(inv.getItems());
		if (active != null) items.add(active);
		for (Item item : items) {
			int c = item instanceof StackableItem ? ((StackableItem) item).count : 1;
			counts.merge(itemKey(item), c, Integer::sum);
		}
		return counts;
	}

	private static boolean isSynchronized(Entity e) {
		if (e instanceof SignTileEntity || e instanceof Composter) return false;
		if (e instanceof Particle)
			return e instanceof TextParticle || e instanceof SmashParticle || e instanceof FireParticle;
		return true;
	}

	/**
	 * A connection with a (possibly not yet logged in) client.
	 */
	public class Session {
		final NetConnection conn;
		@Nullable
		RemotePlayer player;
		String name = "?";
		String uuid = "";
		int levelIdx = 3;
		boolean alive = true;
		@Nullable
		String playerData = null;

		private final Map<Integer, byte[]> known = new HashMap<>();
		private final Set<Integer> sentParticles = new HashSet<>();
		private int trackedLevelIdx = -1;

		Session(NetConnection conn) {
			this.conn = conn;
		}

		@Override
		public String toString() {
			return "Session[" + name + "@" + conn.getAddress() + "]";
		}

		void handle(Packet packet) throws IOException {
			DataInputStream in = packet.reader();
			if (player == null) {
				if (packet.type == Packet.HELLO) handleHello(in);
				return; // Ignore everything else before logging in.
			}

			switch (packet.type) {
				case Packet.C_STATE: handleState(in); break;
				case Packet.C_ACTION: handleAction(in); break;
				case Packet.C_DROP: handleDrop(in); break;
				case Packet.C_CHEST_SET: handleChestSet(in); break;
				case Packet.C_SIGN_SET: handleSignSet(in); break;
				case Packet.C_DEATH: handleDeath(in); break;
				case Packet.C_TOUCH: handleTouch(in); break;
				case Packet.C_PLAYER_DATA: playerData = Packet.readLongString(in); break;
				default:
					Logging.NETWORK.warn("Unexpected packet type {} from {}", packet.type, this);
			}
		}

		private void reject(String reason) {
			Packet.Builder p = new Packet.Builder(Packet.REJECT);
			try {
				p.writeUTF(reason);
			} catch (IOException ignored) {
			}
			conn.send(p);
			conn.close(reason);
		}

		private void handleHello(DataInputStream in) throws IOException {
			int protocol = in.readInt();
			String version = in.readUTF();
			uuid = in.readUTF();
			name = in.readUTF().trim();
			String pass = in.readUTF();

			if (protocol != Packet.PROTOCOL_VERSION || !version.equals(Game.VERSION.toString())) {
				reject("minicraft.network.reject.version");
				return;
			}
			if (!password.isEmpty() && !password.equals(pass)) {
				reject("minicraft.network.reject.password");
				return;
			}
			if (name.isEmpty() || name.length() > 16 || uuid.isEmpty()) {
				reject("minicraft.network.reject.invalid_name");
				return;
			}
			if (getPlayerCount() >= MAX_PLAYERS) {
				reject("minicraft.network.reject.full");
				return;
			}
			for (Session other : sessions) {
				if (other == this || other.player == null) continue;
				if (other.uuid.equals(uuid) || other.name.equalsIgnoreCase(name)) {
					reject("minicraft.network.reject.duplicate");
					return;
				}
			}
			if (name.equalsIgnoreCase(Multiplayer.getUsername())) {
				reject("minicraft.network.reject.duplicate");
				return;
			}

			RemotePlayer rp = new RemotePlayer(name, this);
			File file = getPlayerFile(uuid);
			if (file.exists()) {
				try {
					playerData = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
					JSONObject json = new JSONObject(playerData);
					levelIdx = json.optInt("level", 3);
					rp.x = json.optInt("x", rp.x);
					rp.y = json.optInt("y", rp.y);
					rp.spawnx = json.optInt("spawnx", 0);
					rp.spawny = json.optInt("spawny", 0);
				} catch (IOException | RuntimeException e) {
					Logging.NETWORK.warn("Could not read player data of {}: {}", name, e.getMessage());
					playerData = null;
				}
			}
			if (playerData == null) {
				levelIdx = 3;
				Level surface = World.levels[levelIdx];
				Player host = Game.player;
				if (host != null && surface.getTile(host.spawnx, host.spawny).maySpawn()) {
					rp.spawnx = host.spawnx;
					rp.spawny = host.spawny;
					rp.x = rp.spawnx * 16 + 8;
					rp.y = rp.spawny * 16 + 8;
				} else
					rp.findStartPos(surface);
			}
			if (levelIdx < 0 || levelIdx >= World.levels.length || World.levels[levelIdx] == null) levelIdx = 3;

			player = rp;
			World.levels[levelIdx].add(rp);
			sendWelcome();
			Updater.notifyAll(Multiplayer.format("minicraft.network.player_joined", name));
			Logging.NETWORK.info("{} joined the game from {}", name, conn.getAddress());
		}

		private void sendWelcome() throws IOException {
			Packet.Builder p = new Packet.Builder(Packet.WELCOME);
			p.writeInt(player.eid);
			p.writeInt(Settings.getIdx("mode"));
			p.writeInt(Settings.getIdx("diff"));
			p.writeInt(Updater.tickCount);
			p.writeInt(Updater.gameTime);
			p.writeBoolean(Updater.pastDay1);
			p.writeFloat(Updater.gamespeed);
			p.writeBoolean(AirWizard.beaten);
			p.writeBoolean(ObsidianKnight.beaten);

			p.writeByte(World.levels.length);
			for (Level level : World.levels) {
				p.writeInt(level.depth);
				p.writeInt(level.w);
				p.writeInt(level.h);
				p.writeLong(level.getSeed());
				int n = level.w * level.h;
				byte[] raw = new byte[n * 5];
				for (int i = 0; i < n; i++) {
					raw[i * 2] = (byte) (level.tiles[i] >> 8);
					raw[i * 2 + 1] = (byte) level.tiles[i];
					raw[n * 2 + i * 2] = (byte) (level.data[i] >> 8);
					raw[n * 2 + i * 2 + 1] = (byte) level.data[i];
					raw[n * 4 + i] = (byte) level.treeTypes[i].ordinal();
				}
				p.writeBlob(Packet.compress(raw));
			}

			Map<Map.Entry<Integer, Point>, List<String>> signs = SignDisplay.getSignTexts();
			p.writeInt(signs.size());
			for (Map.Entry<Map.Entry<Integer, Point>, List<String>> e : signs.entrySet())
				writeSign(p, e.getKey().getKey(), e.getKey().getValue().x, e.getKey().getValue().y, e.getValue());

			p.writeByte(levelIdx);
			p.writeInt(player.x);
			p.writeInt(player.y);
			p.writeInt(player.spawnx);
			p.writeInt(player.spawny);
			p.writeLongString(playerData);
			conn.send(p);
		}

		private void handleState(DataInputStream in) throws IOException {
			int newLevel = in.readByte();
			boolean nowAlive = in.readBoolean();
			if (newLevel < 0 || newLevel >= World.levels.length) throw new IOException("Invalid level " + newLevel);

			if (newLevel != levelIdx || nowAlive != alive || nowAlive && player.isRemoved()) {
				levelIdx = newLevel;
				alive = nowAlive;
				if (player.getLevel() != null) player.getLevel().remove(player);
				player.remove();
				player.readNetState(in);
				if (alive) World.levels[levelIdx].add(player);
				return;
			}

			player.readNetState(in);
		}

		private void handleAction(DataInputStream in) throws IOException {
			int seq = in.readInt();
			int kind = in.readByte();
			player.x = in.readInt();
			player.y = in.readInt();
			player.dir = Direction.values[in.readByte()];
			player.stamina = in.readInt();
			String active = in.readUTF();
			int n = in.readInt();
			List<Item> inv = new ArrayList<>();
			for (int i = 0; i < n; i++) inv.add(Items.get(in.readUTF()));

			player.activeItem = active.isEmpty() ? null : Items.get(active);
			Inventory inventory = player.getInventory();
			inventory.clearInv();
			for (Item item : inv) inventory.add(item);

			Map<String, Integer> before = countItems(null, inventory);
			int staminaBefore = player.stamina;

			if (player.getLevel() != null && alive) {
				Multiplayer.executingFor = this;
				try {
					if (kind == 2) player.performRemoteUse();
					else player.performRemoteAttack(kind == 1);
				} finally {
					Multiplayer.executingFor = null;
				}
			}

			// The held item is replaced as a whole; inventory changes are sent as differences, so that
			// items the client received in the meantime are not lost.
			Map<String, Integer> after = countItems(null, inventory);
			Map<String, Integer> removed = new LinkedHashMap<>();
			Map<String, Integer> added = new LinkedHashMap<>();
			for (Map.Entry<String, Integer> e : before.entrySet()) {
				int now = after.getOrDefault(e.getKey(), 0);
				if (now < e.getValue()) removed.put(e.getKey(), e.getValue() - now);
			}
			for (Map.Entry<String, Integer> e : after.entrySet()) {
				int was = before.getOrDefault(e.getKey(), 0);
				if (e.getValue() > was) added.put(e.getKey(), e.getValue() - was);
			}

			Packet.Builder p = new Packet.Builder(Packet.ACTION_RESULT);
			p.writeInt(seq);
			p.writeUTF(player.activeItem == null ? "" : player.activeItem.getData());
			p.writeInt(player.stamina - staminaBefore);
			p.writeBoolean(player.isFishing);
			p.writeInt(player.fishingLevel);
			player.isFishing = false; // Fishing itself is ticked by the client.
			p.writeInt(removed.size());
			for (Map.Entry<String, Integer> e : removed.entrySet()) {
				p.writeUTF(e.getKey());
				p.writeInt(e.getValue());
			}
			p.writeInt(added.size());
			for (Map.Entry<String, Integer> e : added.entrySet()) {
				p.writeUTF(e.getKey());
				p.writeInt(e.getValue());
			}
			conn.send(p);
		}

		private void handleTouch(DataInputStream in) throws IOException {
			int eid = in.readInt();
			int x = in.readInt(), y = in.readInt();
			Direction dir = Direction.values[in.readByte()];
			Level level = player.getLevel();
			if (level == null || !alive) return;
			if (Math.abs(x - player.x) < 64 && Math.abs(y - player.y) < 64) {
				player.x = x;
				player.y = y;
			}
			player.dir = dir;
			for (Entity e : level.getEntityArray()) {
				if (e.eid != eid) continue;
				if (Math.abs(e.x - player.x) > 40 || Math.abs(e.y - player.y) > 40) return; // Too far away.
				Multiplayer.executingFor = this;
				try {
					Entity.touch(e, player);
				} finally {
					Multiplayer.executingFor = null;
				}
				return;
			}
		}

		private void handleDrop(DataInputStream in) throws IOException {
			String data = in.readUTF();
			int x = in.readInt(), y = in.readInt();
			Level level = World.levels[levelIdx];
			if (data.isEmpty() || level == null) return;
			level.dropItem(x, y, Items.get(data));
		}

		@Nullable
		private Chest findChest(int eid) {
			Level level = World.levels[levelIdx];
			if (level == null) return null;
			for (Entity e : level.getEntityArray())
				if (e.eid == eid && e instanceof Chest) return (Chest) e;
			return null;
		}

		private void handleChestSet(DataInputStream in) throws IOException {
			int eid = in.readInt();
			int n = in.readInt();
			List<Item> items = new ArrayList<>();
			for (int i = 0; i < n; i++) items.add(Items.get(in.readUTF()));
			Chest chest = findChest(eid);
			if (chest == null) return;
			Inventory inv = chest.getInventory();
			inv.clearInv();
			for (Item item : items) inv.add(item);
			if (inv.invSize() == 0 && chest instanceof DeathChest) chest.remove();
			onChestChanged(chest, this);
			Display display = Game.getDisplay();
			if (display instanceof ContainerDisplay) ((ContainerDisplay) display).onInvUpdate(chest);
		}

		private void handleSignSet(DataInputStream in) throws IOException {
			int depth = in.readInt();
			int x = in.readShort(), y = in.readShort();
			int n = in.readByte();
			if (n < 0) return;
			List<String> lines = new ArrayList<>();
			for (int i = 0; i < n; i++) lines.add(in.readUTF());
			SignDisplay.updateSign(depth, x, y, lines, false);
			onSignChanged(depth, x, y, lines, this);
		}

		private void handleDeath(DataInputStream in) throws IOException {
			int x = in.readInt(), y = in.readInt();
			int n = in.readInt();
			DeathChest chest = new DeathChest();
			for (int i = 0; i < n; i++) chest.getInventory().add(Items.get(in.readUTF()));
			Level level = World.levels[levelIdx];
			if (level != null && n > 0) level.add(chest, x, y);
			alive = false;
			player.remove();
			Updater.notifyAll(Multiplayer.format("minicraft.network.player_died", name));
		}

		// --- Outgoing -----------------------------------------------------------------------------

		public void sendHurt(int damage, Direction dir, int staminaCost) {
			Packet.Builder p = new Packet.Builder(Packet.HURT);
			try {
				p.writeInt(damage);
				p.writeByte(dir.ordinal());
				p.writeInt(staminaCost);
			} catch (IOException ignored) {
			}
			conn.send(p);
		}

		public void giveItem(Item item) {
			Packet.Builder p = new Packet.Builder(Packet.GIVE_ITEM);
			try {
				p.writeUTF(item.getData());
			} catch (IOException ignored) {
			}
			conn.send(p);
		}

		public void sendSound(String key) {
			Packet.Builder p = new Packet.Builder(Packet.SOUND);
			try {
				p.writeUTF(key);
			} catch (IOException ignored) {
			}
			conn.send(p);
		}

		public void sendNotification(String message) {
			Packet.Builder p = new Packet.Builder(Packet.NOTIFY);
			try {
				p.writeBoolean(false);
				p.writeUTF(message);
			} catch (IOException ignored) {
			}
			conn.send(p);
		}

		public void sendAchievement(String id) {
			Packet.Builder p = new Packet.Builder(Packet.ACHIEVEMENT);
			try {
				p.writeUTF(id);
			} catch (IOException ignored) {
			}
			conn.send(p);
		}

		public void sendOpenSign(int depth, int x, int y) {
			Packet.Builder p = new Packet.Builder(Packet.OPEN_SIGN);
			try {
				p.writeInt(depth);
				p.writeShort(x);
				p.writeShort(y);
			} catch (IOException ignored) {
			}
			conn.send(p);
		}

		void sendTime() {
			Packet.Builder p = new Packet.Builder(Packet.TIME);
			try {
				p.writeInt(Updater.tickCount);
				p.writeInt(Updater.gameTime);
				p.writeFloat(Updater.gamespeed);
				p.writeBoolean(Updater.pastDay1);
			} catch (IOException ignored) {
			}
			conn.send(p);
		}

		void sendChestContent(Chest chest) {
			Packet.Builder p = new Packet.Builder(Packet.CHEST_CONTENT);
			try {
				p.writeInt(chest.eid);
				List<Item> items = chest.getInventory().getItems();
				p.writeInt(items.size());
				for (Item item : items) p.writeUTF(item.getData());
			} catch (IOException ignored) {
			}
			conn.send(p);
		}

		void sendDisconnect(String reason) {
			Packet.Builder p = new Packet.Builder(Packet.DISCONNECT);
			try {
				p.writeUTF(reason);
			} catch (IOException ignored) {
			}
			conn.send(p);
			conn.close(reason);
		}

		private byte[] getState(Entity e) {
			Packet.Builder b = new Packet.Builder((byte) 0);
			try {
				e.writeNetState(b);
			} catch (IOException ignored) {
			}
			return b.toBytes();
		}

		/** Sends entity additions, changes and removals around this client's player. */
		void syncEntities() {
			if (trackedLevelIdx != levelIdx) {
				Packet.Builder p = new Packet.Builder(Packet.CLEAR_ENTITIES);
				try {
					p.writeByte(levelIdx);
				} catch (IOException ignored) {
				}
				conn.send(p);
				known.clear();
				sentParticles.clear();
				trackedLevelIdx = levelIdx;
			}

			Level level = World.levels[levelIdx];
			if (level == null) return;
			int cx = player.x, cy = player.y;
			Set<Integer> present = new HashSet<>();
			Set<Integer> presentParticles = new HashSet<>();

			for (Entity e : level.getEntityArray()) {
				if (e == player || e.isRemoved() || !isSynchronized(e)) continue;
				if (Math.abs(e.x - cx) > TRACK_RANGE_X || Math.abs(e.y - cy) > TRACK_RANGE_Y) continue;

				if (e instanceof Particle) {
					presentParticles.add(e.eid);
					if (sentParticles.add(e.eid)) sendAdd(e, getState(e));
					continue;
				}

				present.add(e.eid);
				byte[] state = getState(e);
				byte[] prev = known.get(e.eid);
				if (prev == null) {
					known.put(e.eid, sendAdd(e, state) ? state : UNSUPPORTED);
				} else if (prev != UNSUPPORTED && !Arrays.equals(prev, state)) {
					known.put(e.eid, state);
					Packet.Builder p = new Packet.Builder(Packet.ENTITY_STATE);
					try {
						p.writeInt(e.eid);
						p.write(state);
					} catch (IOException ignored) {
					}
					conn.send(p);
				}
			}

			for (Iterator<Map.Entry<Integer, byte[]>> it = known.entrySet().iterator(); it.hasNext(); ) {
				Map.Entry<Integer, byte[]> entry = it.next();
				if (present.contains(entry.getKey())) continue;
				it.remove();
				if (entry.getValue() == UNSUPPORTED) continue;
				Packet.Builder p = new Packet.Builder(Packet.ENTITY_REMOVE);
				try {
					p.writeInt(entry.getKey());
				} catch (IOException ignored) {
				}
				conn.send(p);
			}
			sentParticles.retainAll(presentParticles);
		}

		private boolean sendAdd(Entity e, byte[] state) {
			try {
				if (e instanceof Player) {
					Packet.Builder p = new Packet.Builder(Packet.PLAYER_ADD);
					p.writeInt(e.eid);
					p.writeUTF(e instanceof RemotePlayer ? ((RemotePlayer) e).username : Multiplayer.getUsername());
					p.writeByte(levelIdx);
					p.write(state);
					conn.send(p);
					return true;
				}

				String data = Save.writeEntity(e, false);
				if (data.isEmpty()) return false;
				Packet.Builder p = new Packet.Builder(Packet.ENTITY_ADD);
				p.writeLongString(data);
				p.write(state);
				conn.send(p);
				return true;
			} catch (IOException ex) {
				return false;
			}
		}

		void savePlayerData() {
			if (playerData == null || uuid.isEmpty()) return;
			try {
				File dir = getPlayerDir();
				if (!dir.exists() && !dir.mkdirs()) throw new IOException("Could not create " + dir);
				Files.write(getPlayerFile(uuid).toPath(), playerData.getBytes(StandardCharsets.UTF_8));
			} catch (IOException e) {
				Logging.NETWORK.error("Could not save player data of {}: {}", name, e.getMessage());
			}
		}

		void removePlayer() {
			if (player != null) {
				if (player.getLevel() != null) player.getLevel().remove(player);
				player.remove();
			}
		}

		void onDisconnected() {
			if (player == null) return;
			savePlayerData();
			removePlayer();
			Updater.notifyAll(Multiplayer.format("minicraft.network.player_left", name));
			Logging.NETWORK.info("{} left the game ({})", name, conn.getCloseReason());
			player = null;
		}
	}
}
