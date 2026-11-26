package minicraft.network;

import minicraft.core.Game;
import minicraft.core.Updater;
import minicraft.core.World;
import minicraft.core.io.Settings;
import minicraft.core.io.Sound;
import minicraft.entity.Direction;
import minicraft.entity.Entity;
import minicraft.entity.furniture.Chest;
import minicraft.entity.mob.AirWizard;
import minicraft.entity.mob.ObsidianKnight;
import minicraft.entity.mob.Player;
import minicraft.entity.mob.RemotePlayer;
import minicraft.item.ArmorItem;
import minicraft.item.Inventory;
import minicraft.item.Item;
import minicraft.item.Items;
import minicraft.item.PotionItem;
import minicraft.item.PotionType;
import minicraft.item.Recipe;
import minicraft.item.StackableItem;
import minicraft.level.Level;
import minicraft.level.tile.Tiles;
import minicraft.level.tile.TreeTile;
import minicraft.saveload.Load;
import minicraft.screen.AchievementsDisplay;
import minicraft.screen.ContainerDisplay;
import minicraft.screen.CraftingDisplay;
import minicraft.screen.Display;
import minicraft.screen.PopupDisplay;
import minicraft.screen.SignDisplay;
import minicraft.screen.TitleDisplay;
import minicraft.util.Logging;
import org.jetbrains.annotations.Nullable;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The client side of a multiplayer game: mirrors the host's world and sends this player's
 * movement and actions to the host.
 */
public class MultiplayerClient {
	public enum State {CONNECTING, LOADING, PLAYING, CLOSED}

	private static final int CONNECT_TIMEOUT = 8000;
	private static final int ACTION_TIMEOUT = 90; // ticks

	private final String host;
	private final int port;
	private final String password;

	private volatile NetConnection conn;
	private volatile State state = State.CONNECTING;
	private volatile String error = null;

	private int playerEid = -1;
	private final Map<Integer, Entity> entities = new HashMap<>();

	private int actionSeq = 0;
	private int pendingAction = -1;
	private int pendingTicks = 0;

	private byte[] lastState = null;
	private int stateTimer = 0;
	private int dataTimer = 0;

	public MultiplayerClient(String host, int port, String password) {
		this.host = host;
		this.port = port;
		this.password = password == null ? "" : password;
	}

	/**
	 * Parses "host", "host:port" or "[ipv6]:port".
	 * @return {host, port} or null if invalid.
	 */
	@Nullable
	public static Object[] parseAddress(String address) {
		address = address.trim();
		if (address.isEmpty()) return null;
		String hostPart = address;
		int port = MultiplayerServer.DEFAULT_PORT;
		if (address.startsWith("[")) {
			int end = address.indexOf(']');
			if (end < 0) return null;
			hostPart = address.substring(1, end);
			String rest = address.substring(end + 1);
			if (rest.startsWith(":")) {
				try {
					port = Integer.parseInt(rest.substring(1));
				} catch (NumberFormatException e) {
					return null;
				}
			}
		} else if (address.indexOf(':') >= 0 && address.indexOf(':') == address.lastIndexOf(':')) {
			hostPart = address.substring(0, address.indexOf(':'));
			try {
				port = Integer.parseInt(address.substring(address.indexOf(':') + 1));
			} catch (NumberFormatException e) {
				return null;
			}
		}
		if (port <= 0 || port > 65535 || hostPart.isEmpty()) return null;
		return new Object[] {hostPart, port};
	}

	/** Connects in the background and logs in; the world arrives later through {@link #tick()}. */
	public void connect() {
		Multiplayer.setClient(this);
		String username = Multiplayer.getUsername();
		String uuid = Multiplayer.getUUID();
		Thread t = new Thread(() -> {
			try {
				Socket socket = new Socket();
				socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT);
				NetConnection c = new NetConnection(socket);
				c.start();
				Packet.Builder p = new Packet.Builder(Packet.HELLO);
				p.writeInt(Packet.PROTOCOL_VERSION);
				p.writeUTF(Game.VERSION.toString());
				p.writeUTF(uuid);
				p.writeUTF(username);
				p.writeUTF(password);
				c.send(p);
				conn = c;
				state = State.LOADING;
			} catch (IOException e) {
				Logging.NETWORK.warn("Could not connect to {}:{}: {}", host, port, e.getMessage());
				error = "minicraft.network.connect_failed";
				state = State.CLOSED;
			}
		}, "Minicraft Connect");
		t.setDaemon(true);
		t.start();
	}

	public State getState() {
		return state;
	}

	@Nullable
	public String getError() {
		return error;
	}

	public String getAddress() {
		return host + ":" + port;
	}

	public int getPlayerEid() {
		return playerEid;
	}

	public boolean isActionPending() {
		return pendingAction >= 0;
	}

	/** Leaves the game, after sending the player data to the host. */
	public void disconnect() {
		if (conn != null && !conn.isClosed()) {
			if (state == State.PLAYING) sendPlayerData();
			conn.close("minicraft.network.disconnected");
		}
		state = State.CLOSED;
		Multiplayer.setClient(null);
	}

	private void fail(String reason) {
		if (state == State.CLOSED) return;
		boolean wasPlaying = state == State.PLAYING;
		error = reason;
		state = State.CLOSED;
		if (conn != null) conn.close(reason);
		Multiplayer.setClient(null);
		if (wasPlaying) {
			World.onWorldExits();
			Game.setDisplay(new TitleDisplay());
			Game.setDisplay(new PopupDisplay(null, reason));
		}
	}

	// ---------------------------------------------------------------------------------------------
	// Game loop

	void tick() {
		if (state == State.CLOSED) {
			Multiplayer.setClient(null);
			return;
		}
		NetConnection c = conn;
		if (c == null) return;

		Packet packet;
		while (state != State.CLOSED && (packet = c.poll()) != null) {
			try {
				handle(packet);
			} catch (IOException | RuntimeException e) {
				Logging.NETWORK.error(e, "Could not handle packet {} from the host", packet.type);
				fail("minicraft.network.protocol_error");
				return;
			}
		}

		if (c.isClosed() && state != State.CLOSED)
			fail(c.getCloseReason() == null ? "minicraft.network.connection_lost" : c.getCloseReason());

		if (pendingAction >= 0 && ++pendingTicks > ACTION_TIMEOUT)
			pendingAction = -1;
	}

	void postTick() {
		if (state != State.PLAYING || Game.player == null) return;
		Player player = Game.player;

		Packet.Builder b = new Packet.Builder((byte) 0);
		try {
			b.writeByte(Game.currentLevel);
			b.writeBoolean(!player.isRemoved());
			player.writeNetState(b);
		} catch (IOException ignored) {
		}
		byte[] st = b.toBytes();
		if (++stateTimer >= 20 || lastState == null || !Arrays.equals(st, lastState)) {
			stateTimer = 0;
			lastState = st;
			Packet.Builder p = new Packet.Builder(Packet.C_STATE);
			try {
				p.write(st);
			} catch (IOException ignored) {
			}
			conn.send(p);
		}

		if (++dataTimer >= 600) {
			dataTimer = 0;
			sendPlayerData();
		}
	}

	// ---------------------------------------------------------------------------------------------
	// Outgoing

	/**
	 * Lets the host execute an interaction of this player with the world.
	 * @param kind 0 = attack / use item, 1 = power glove pick up, 2 = use furniture
	 */
	public void sendAction(int kind) {
		Player p = Game.player;
		pendingAction = ++actionSeq;
		pendingTicks = 0;
		Packet.Builder b = new Packet.Builder(Packet.C_ACTION);
		try {
			b.writeInt(pendingAction);
			b.writeByte(kind);
			b.writeInt(p.x);
			b.writeInt(p.y);
			b.writeByte(p.dir.ordinal());
			b.writeInt(p.stamina);
			b.writeUTF(p.activeItem == null ? "" : p.activeItem.getData());
			List<Item> items = p.getInventory().getItems();
			b.writeInt(items.size());
			for (Item item : items) b.writeUTF(item.getData());
		} catch (IOException ignored) {
		}
		conn.send(b);
	}

	void sendTouch(Entity e) {
		if (state != State.PLAYING || !entities.containsKey(e.eid)) return;
		Packet.Builder b = new Packet.Builder(Packet.C_TOUCH);
		try {
			b.writeInt(e.eid);
			b.writeInt(Game.player.x);
			b.writeInt(Game.player.y);
			b.writeByte(Game.player.dir.ordinal());
		} catch (IOException ignored) {
		}
		conn.send(b);
	}

	public void sendDrop(Item item) {
		if (Game.player == null) return;
		sendDrop(item, Game.player.x, Game.player.y);
	}

	/** Lets the host drop an item into the world at the given position on this player's level. */
	public void sendDrop(Item item, int x, int y) {
		if (item == null || conn == null) return;
		Packet.Builder b = new Packet.Builder(Packet.C_DROP);
		try {
			b.writeUTF(item.getData());
			b.writeInt(x);
			b.writeInt(y);
		} catch (IOException ignored) {
		}
		conn.send(b);
	}

	public void sendDeath(List<Item> items) {
		Player p = Game.player;
		Packet.Builder b = new Packet.Builder(Packet.C_DEATH);
		try {
			b.writeInt(p.x);
			b.writeInt(p.y);
			b.writeInt(items.size());
			for (Item item : items) b.writeUTF(item.getData());
		} catch (IOException ignored) {
		}
		conn.send(b);
	}

	void sendChest(Chest chest) {
		Packet.Builder b = new Packet.Builder(Packet.C_CHEST_SET);
		try {
			b.writeInt(chest.eid);
			List<Item> items = chest.getInventory().getItems();
			b.writeInt(items.size());
			for (Item item : items) b.writeUTF(item.getData());
		} catch (IOException ignored) {
		}
		conn.send(b);
	}

	void sendSign(int depth, int x, int y, List<String> lines) {
		Packet.Builder b = new Packet.Builder(Packet.C_SIGN_SET);
		try {
			b.writeInt(depth);
			b.writeShort(x);
			b.writeShort(y);
			b.writeByte(lines.size());
			for (String line : lines) b.writeUTF(line);
		} catch (IOException ignored) {
		}
		conn.send(b);
	}

	public void sendPlayerData() {
		if (Game.player == null || conn == null) return;
		Packet.Builder b = new Packet.Builder(Packet.C_PLAYER_DATA);
		try {
			b.writeLongString(writePlayerData(Game.player).toString());
		} catch (IOException ignored) {
		}
		conn.send(b);
	}

	// ---------------------------------------------------------------------------------------------
	// Incoming

	private void handle(Packet packet) throws IOException {
		DataInputStream in = packet.reader();
		switch (packet.type) {
			case Packet.WELCOME: handleWelcome(in); break;
			case Packet.REJECT:
			case Packet.DISCONNECT:
				fail(in.readUTF());
				break;
			case Packet.TILE: {
				Level level = World.levels[in.readByte()];
				int x = in.readShort(), y = in.readShort();
				short id = in.readShort();
				int data = in.readShort() & 0xFFFF;
				if (level != null) level.setTile(x, y, Tiles.get(id), data);
				break;
			}
			case Packet.ENTITY_ADD: handleEntityAdd(in); break;
			case Packet.PLAYER_ADD: handlePlayerAdd(in); break;
			case Packet.ENTITY_STATE: {
				Entity e = entities.get(in.readInt());
				if (e != null) e.readNetState(in);
				break;
			}
			case Packet.ENTITY_REMOVE: {
				Entity e = entities.remove(in.readInt());
				if (e != null) removeEntity(e);
				break;
			}
			case Packet.CLEAR_ENTITIES:
				in.readByte();
				for (Entity e : entities.values()) removeEntity(e);
				entities.clear();
				break;
			case Packet.TIME:
				Updater.setTime(in.readInt());
				Updater.gameTime = in.readInt();
				Updater.gamespeed = in.readFloat();
				Updater.pastDay1 = in.readBoolean();
				break;
			case Packet.HURT: {
				int damage = in.readInt();
				Direction dir = Direction.values[in.readByte()];
				int stamina = in.readInt();
				if (Game.player != null && !Game.player.isRemoved()) {
					Game.player.hurt(damage, dir);
					if (stamina > 0) Game.player.payStamina(stamina);
				}
				break;
			}
			case Packet.GIVE_ITEM: receiveItem(Items.get(in.readUTF())); break;
			case Packet.ACTION_RESULT: handleActionResult(in); break;
			case Packet.NOTIFY: {
				boolean localize = in.readBoolean();
				String msg = in.readUTF();
				if (localize) Updater.notifyAll(msg);
				else Game.notifications.add(msg);
				break;
			}
			case Packet.CHEST_CONTENT: {
				Entity e = entities.get(in.readInt());
				int n = in.readInt();
				List<Item> items = new ArrayList<>();
				for (int i = 0; i < n; i++) items.add(Items.get(in.readUTF()));
				if (e instanceof Chest) {
					Inventory inv = ((Chest) e).getInventory();
					inv.clearInv();
					for (Item item : items) inv.add(item);
					Display display = Game.getDisplay();
					if (display instanceof ContainerDisplay) ((ContainerDisplay) display).onInvUpdate((Chest) e);
				}
				break;
			}
			case Packet.SIGN_UPDATE: {
				int depth = in.readInt();
				int x = in.readShort(), y = in.readShort();
				int n = in.readByte();
				if (n < 0) {
					if (SignDisplay.getSign(depth, x, y) != null) SignDisplay.removeSign(depth, x, y, false);
				} else {
					List<String> lines = new ArrayList<>();
					for (int i = 0; i < n; i++) lines.add(in.readUTF());
					SignDisplay.updateSign(depth, x, y, lines, false);
				}
				break;
			}
			case Packet.SOUND: Sound.play(in.readUTF()); break;
			case Packet.OPEN_SIGN: {
				int depth = in.readInt();
				int x = in.readShort(), y = in.readShort();
				Level level = World.levels[World.lvlIdx(depth)];
				if (level != null) Game.setDisplay(new SignDisplay(level, x, y));
				break;
			}
			case Packet.ACHIEVEMENT: AchievementsDisplay.setAchievement(in.readUTF(), true); break;
			default:
				Logging.NETWORK.warn("Unknown packet type {} from the host", packet.type);
		}
	}

	private void removeEntity(Entity e) {
		Level level = e.getLevel();
		if (level != null) level.removeNow(e);
	}

	private void handleWelcome(DataInputStream in) throws IOException {
		playerEid = in.readInt();
		Settings.setIdx("mode", in.readInt());
		Settings.setIdx("diff", in.readInt());
		int tickCount = in.readInt();
		int gameTime = in.readInt();
		boolean pastDay1 = in.readBoolean();
		float gamespeed = in.readFloat();
		AirWizard.beaten = in.readBoolean();
		ObsidianKnight.beaten = in.readBoolean();

		int levelCount = in.readByte();
		Level[] levels = new Level[levelCount];
		// Levels are sent in array order; parents (the level above) are linked afterwards where needed.
		for (int i = 0; i < levelCount; i++) {
			int depth = in.readInt();
			int w = in.readInt();
			int h = in.readInt();
			long seed = in.readLong();
			byte[] raw = Packet.decompress(Packet.readBlob(in), w * h * 5);
			Level level = new Level(w, h, seed, depth, null, false);
			int n = w * h;
			TreeTile.TreeType[] treeTypes = TreeTile.TreeType.values();
			for (int t = 0; t < n; t++) {
				level.tiles[t] = (short) (((raw[t * 2] & 0xFF) << 8) | (raw[t * 2 + 1] & 0xFF));
				level.data[t] = (short) (((raw[n * 2 + t * 2] & 0xFF) << 8) | (raw[n * 2 + t * 2 + 1] & 0xFF));
				int tree = raw[n * 4 + t] & 0xFF;
				level.treeTypes[t] = tree < treeTypes.length ? treeTypes[tree] : TreeTile.TreeType.OAK;
			}
			levels[i] = level;
		}

		SignDisplay.resetSignTexts();
		int signs = in.readInt();
		for (int i = 0; i < signs; i++) {
			int depth = in.readInt();
			int x = in.readShort(), y = in.readShort();
			int n = in.readByte();
			List<String> lines = new ArrayList<>();
			for (int l = 0; l < n; l++) lines.add(in.readUTF());
			SignDisplay.updateSign(depth, x, y, lines, false);
		}

		int levelIdx = in.readByte();
		int x = in.readInt(), y = in.readInt();
		int spawnx = in.readInt(), spawny = in.readInt();
		String data = Packet.readLongString(in);

		Player player = World.initMultiplayerWorld(levels, playerEid);
		Updater.setTime(tickCount);
		Updater.gameTime = gameTime;
		Updater.pastDay1 = pastDay1;
		Updater.gamespeed = gamespeed;

		player.x = x;
		player.y = y;
		player.spawnx = spawnx;
		player.spawny = spawny;
		if (data != null) {
			try {
				readPlayerData(player, new JSONObject(data));
			} catch (RuntimeException e) {
				Logging.NETWORK.warn("Invalid player data from host: {}", e.getMessage());
			}
		}
		Game.currentLevel = levelIdx;
		World.levels[levelIdx].add(player);

		state = State.PLAYING;
		lastState = null;
		Game.setDisplay(null);
		Logging.NETWORK.info("Joined multiplayer game at {}", getAddress());
	}

	private void handleEntityAdd(DataInputStream in) throws IOException {
		String data = Packet.readLongString(in);
		if (data == null) return;
		int eid;
		try {
			String inner = data.substring(data.indexOf('[') + 1, data.lastIndexOf(']'));
			eid = Integer.parseInt(inner.split(":")[2]);
		} catch (RuntimeException e) {
			return;
		}
		if (eid == playerEid) return;
		Entity existing = entities.remove(eid);
		if (existing != null) removeEntity(existing);

		Entity e = Load.loadEntity(data, Game.VERSION, false);
		if (e == null) return;
		e.eid = eid;
		e.readNetState(in);
		entities.put(eid, e);
	}

	private void handlePlayerAdd(DataInputStream in) throws IOException {
		int eid = in.readInt();
		String name = in.readUTF();
		int levelIdx = in.readByte();
		if (eid == playerEid) return;
		Entity existing = entities.remove(eid);
		if (existing != null) removeEntity(existing);

		RemotePlayer rp = new RemotePlayer(name, null);
		rp.eid = eid;
		rp.readNetState(in);
		Level level = World.levels[levelIdx];
		if (level == null) return;
		level.add(rp);
		entities.put(eid, rp);
	}

	private void handleActionResult(DataInputStream in) throws IOException {
		int seq = in.readInt();
		String active = in.readUTF();
		int staminaDelta = in.readInt();
		Player p = Game.player;
		p.activeItem = active.isEmpty() ? null : Items.get(active);
		p.stamina = Math.max(0, Math.min(Player.maxStamina, p.stamina + staminaDelta));
		boolean fishing = in.readBoolean();
		int fishingLevel = in.readInt();
		if (fishing) {
			p.isFishing = true;
			p.fishingLevel = fishingLevel;
			p.fishingTicks = p.maxFishingTicks;
		}

		Inventory inv = p.getInventory();
		int removed = in.readInt();
		for (int i = 0; i < removed; i++) {
			String key = in.readUTF();
			int count = in.readInt();
			Item item = Items.get(key);
			if (item instanceof StackableItem) {
				inv.removeItems(item, count);
			} else {
				for (int c = 0; c < count; c++) {
					List<Item> items = inv.getItems();
					for (int idx = 0; idx < items.size(); idx++) {
						if (items.get(idx).getData().equals(key)) {
							inv.remove(idx);
							break;
						}
					}
				}
			}
		}
		int added = in.readInt();
		for (int i = 0; i < added; i++) {
			String key = in.readUTF();
			int count = in.readInt();
			Item item = Items.get(key);
			if (item instanceof StackableItem) {
				((StackableItem) item).count = count;
				addOrDrop(item);
			} else {
				for (int c = 0; c < count; c++) addOrDrop(Items.get(key));
			}
		}

		if (seq == pendingAction) pendingAction = -1;
	}

	private void addOrDrop(Item item) {
		Inventory inv = Game.player.getInventory();
		int total = item instanceof StackableItem ? ((StackableItem) item).count : 1;
		int added = inv.add(item);
		if (added < total) {
			Item rest = item.copy();
			if (rest instanceof StackableItem) ((StackableItem) rest).count = total - added;
			sendDrop(rest);
		}
	}

	/** An item picked up by this player on the host. */
	private void receiveItem(Item item) {
		Player p = Game.player;
		if (p == null) return;
		if (item instanceof StackableItem && ((StackableItem) item).stacksWith(p.activeItem)) {
			((StackableItem) p.activeItem).count += ((StackableItem) item).count;
		} else
			addOrDrop(item);
		p.addScore(1);
	}

	// ---------------------------------------------------------------------------------------------
	// Player data, stored by the host per player id.

	static JSONObject writePlayerData(Player p) {
		JSONObject json = new JSONObject();
		json.put("version", Game.VERSION.toString());
		json.put("x", p.x);
		json.put("y", p.y);
		json.put("level", Game.currentLevel);
		json.put("spawnx", p.spawnx);
		json.put("spawny", p.spawny);
		json.put("health", p.health);
		json.put("hunger", p.hunger);
		json.put("stamina", p.stamina);
		json.put("armor", p.armor);
		json.put("armorDamageBuffer", p.armorDamageBuffer);
		json.put("curArmor", p.curArmor == null ? "" : p.curArmor.getName());
		json.put("score", p.getScore());
		json.put("shirtColor", p.shirtColor);
		json.put("dead", p.isRemoved());

		JSONObject potions = new JSONObject();
		for (Map.Entry<PotionType, Integer> e : p.potioneffects.entrySet())
			potions.put(e.getKey().name(), e.getValue());
		json.put("potions", potions);

		json.put("activeItem", p.activeItem == null ? "" : p.activeItem.getData());
		JSONArray inv = new JSONArray();
		for (Item item : p.getInventory().getItems()) inv.put(item.getData());
		json.put("inventory", inv);

		JSONObject recipes = new JSONObject();
		for (Recipe recipe : CraftingDisplay.getUnlockedRecipes()) {
			JSONArray costs = new JSONArray();
			recipe.getCosts().forEach((c, i) -> costs.put(c + "_" + i));
			recipes.put(recipe.getProduct().getName() + "_" + recipe.getAmount(), costs);
		}
		json.put("recipes", recipes);
		return json;
	}

	static void readPlayerData(Player p, JSONObject json) {
		if (json.optBoolean("dead", false)) {
			// Died while disconnecting; start fresh at the spawn point.
			p.x = p.spawnx * 16 + 8;
			p.y = p.spawny * 16 + 8;
			return;
		}
		p.health = json.optInt("health", p.health);
		p.hunger = json.optInt("hunger", p.hunger);
		p.stamina = json.optInt("stamina", p.stamina);
		p.armor = json.optInt("armor", 0);
		p.armorDamageBuffer = json.optInt("armorDamageBuffer", 0);
		String armor = json.optString("curArmor", "");
		Item armorItem = armor.isEmpty() ? null : Items.get(armor, true);
		p.curArmor = armorItem instanceof ArmorItem ? (ArmorItem) armorItem : null;
		p.setScore(json.optInt("score", 0));
		p.shirtColor = json.optInt("shirtColor", p.shirtColor);

		JSONObject potions = json.optJSONObject("potions");
		if (potions != null) {
			for (String key : potions.keySet()) {
				try {
					PotionItem.applyPotion(p, PotionType.valueOf(key), potions.getInt(key));
				} catch (IllegalArgumentException ignored) {
				}
			}
		}

		String active = json.optString("activeItem", "");
		p.activeItem = active.isEmpty() ? null : Items.get(active, true);
		JSONArray inv = json.optJSONArray("inventory");
		p.getInventory().clearInv();
		if (inv != null) {
			for (int i = 0; i < inv.length(); i++) {
				Item item = Items.get(inv.getString(i), true);
				if (item != null) p.getInventory().add(item);
			}
		}

		JSONObject recipes = json.optJSONObject("recipes");
		if (recipes != null) {
			ArrayList<Recipe> list = new ArrayList<>();
			for (String key : recipes.keySet()) {
				JSONArray costsJson = recipes.getJSONArray(key);
				String[] costs = new String[costsJson.length()];
				for (int j = 0; j < costs.length; j++) costs[j] = costsJson.getString(j);
				list.add(new Recipe(key, costs));
			}
			CraftingDisplay.loadUnlockedRecipes(list);
		}
	}
}
