package minicraft.screen;

import minicraft.core.Game;
import minicraft.core.io.InputHandler;
import minicraft.core.io.Localization;
import minicraft.gfx.Color;
import minicraft.gfx.Font;
import minicraft.gfx.Screen;
import minicraft.network.Multiplayer;
import minicraft.network.MultiplayerServer;
import minicraft.saveload.Save;
import minicraft.screen.entry.BlankEntry;
import minicraft.screen.entry.InputEntry;
import minicraft.screen.entry.ListEntry;
import minicraft.screen.entry.SelectEntry;
import minicraft.screen.entry.StringEntry;
import minicraft.util.Logging;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Opens the current world for other players, or shows the status of the opened world.
 */
public class HostDisplay extends Display {
	private int lastPlayerCount = -1;

	public HostDisplay() {
		super(true);
		build();
	}

	private void build() {
		List<ListEntry> entries = new ArrayList<>();
		MultiplayerServer server = Multiplayer.getServer();

		if (server == null || !server.isRunning()) {
			if (MultiplayerDisplay.savedUsername == null) MultiplayerDisplay.savedUsername = "";
			InputEntry name = new InputEntry("minicraft.displays.multiplayer.name", MultiplayerDisplay.NAME_REGEX, 16, MultiplayerDisplay.savedUsername);
			InputEntry port = new InputEntry("minicraft.displays.host.port", "[0-9]+", 5, String.valueOf(MultiplayerServer.DEFAULT_PORT)) {
				@Override
				public boolean isValid() {
					if (!super.isValid()) return false;
					int p = Integer.parseInt(getUserInput());
					return p > 0 && p <= 65535;
				}
			};
			InputEntry password = new InputEntry("minicraft.displays.host.password", MultiplayerDisplay.PASSWORD_REGEX, 32, "");

			entries.add(name);
			entries.add(port);
			entries.add(password);
			entries.add(new BlankEntry());
			entries.add(new SelectEntry("minicraft.displays.host.open", () -> {
				if (!name.isValid() || !port.isValid()) return;
				MultiplayerDisplay.savedUsername = name.getUserInput();
				new Save(); // Remember the name.
				try {
					Multiplayer.startServer(Integer.parseInt(port.getUserInput()), password.getUserInput());
					Game.notifications.add(Localization.getLocalized("minicraft.notification.world_opened", port.getUserInput()));
					build();
				} catch (IOException e) {
					Logging.NETWORK.error("Could not open the world: {}", e.getMessage());
					Game.setDisplay(new PopupDisplay(null, Localization.getLocalized("minicraft.displays.host.open_failed", e.getMessage())));
				}
			}) {
				@Override
				public void render(Screen screen, int x, int y, boolean isSelected) {
					Font.draw(toString(), screen, x, y, isSelected ? Color.GREEN : Color.CYAN);
				}
			});
			entries.add(new BlankEntry());
			entries.addAll(java.util.Arrays.asList(StringEntry.useLines(Color.GRAY, "minicraft.displays.host.help.0", "minicraft.displays.host.help.1", "minicraft.displays.host.help.2")));
		} else {
			entries.add(new StringEntry(Localization.getLocalized("minicraft.displays.host.running", server.getPort()), Color.GREEN, false));
			entries.add(new StringEntry("minicraft.displays.host.addresses", Color.GRAY));
			for (String address : getLocalAddresses())
				entries.add(new StringEntry(address + ":" + server.getPort(), Color.WHITE, false));
			entries.add(new BlankEntry());

			List<String> players = server.getPlayerNames();
			lastPlayerCount = players.size();
			entries.add(new StringEntry(Localization.getLocalized("minicraft.displays.host.players", players.size()), Color.YELLOW, false));
			for (String player : players)
				entries.add(new StringEntry(player, Color.WHITE, false));
			entries.add(new BlankEntry());
			entries.add(new SelectEntry("minicraft.displays.host.close", () -> {
				Multiplayer.stopServer();
				build();
			}));
		}

		menus = new Menu[] {
			new Menu.Builder(false, 2, RelPos.CENTER, entries)
				.setTitle("minicraft.displays.host.title")
				.setDisplayLength(12)
				.createMenu()
		};
	}

	@Override
	public void tick(InputHandler input) {
		super.tick(input);
		MultiplayerServer server = Multiplayer.getServer();
		if (server != null && server.isRunning() && server.getPlayerCount() != lastPlayerCount)
			build(); // Refresh the player list.
	}

	/** The addresses other devices in the local network can probably use to reach this computer. */
	public static List<String> getLocalAddresses() {
		List<String> result = new ArrayList<>();
		try {
			for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
				if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
				for (InetAddress address : Collections.list(ni.getInetAddresses())) {
					if (address instanceof Inet4Address && !address.isLoopbackAddress())
						result.add(address.getHostAddress());
				}
			}
		} catch (SocketException e) {
			Logging.NETWORK.debug("Could not list network interfaces: {}", e.getMessage());
		}
		if (result.isEmpty()) result.add("127.0.0.1");
		return result;
	}
}
