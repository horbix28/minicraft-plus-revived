package minicraft.screen;

import minicraft.core.Game;
import minicraft.core.io.InputHandler;
import minicraft.core.io.Localization;
import minicraft.gfx.Color;
import minicraft.gfx.Ellipsis;
import minicraft.gfx.Ellipsis.SequentialEllipsis;
import minicraft.gfx.Font;
import minicraft.gfx.Screen;
import minicraft.network.MultiplayerClient;
import minicraft.saveload.Save;
import minicraft.screen.entry.BlankEntry;
import minicraft.screen.entry.InputEntry;
import minicraft.screen.entry.SelectEntry;
import minicraft.screen.entry.StringEntry;

/**
 * Lets the player join a world hosted by another player, by IP address (and optional port).
 */
public class MultiplayerDisplay extends Display {

	// Stored in the preferences.
	public static String savedIP = "";
	public static String savedUUID = "";
	public static String savedUsername = "";

	public static final String NAME_REGEX = "[a-zA-Z0-9_\\-]+";
	public static final String PASSWORD_REGEX = "[\\x21-\\x7E]*";
	private static final String ADDRESS_REGEX = "[a-zA-Z0-9.:\\-\\[\\]%]+";

	public MultiplayerDisplay() {
		super(true);
		if (savedIP == null) savedIP = "";
		if (savedUsername == null) savedUsername = "";

		InputEntry address = new InputEntry("minicraft.displays.multiplayer.address", ADDRESS_REGEX, 48, savedIP);
		InputEntry name = new InputEntry("minicraft.displays.multiplayer.name", NAME_REGEX, 16, savedUsername);
		InputEntry password = new InputEntry("minicraft.displays.multiplayer.password", PASSWORD_REGEX, 32, "") {
			@Override
			public String toString() {
				// Don't show the password on screen.
				return Localization.getLocalized("minicraft.displays.multiplayer.password") + ": " + getUserInput().replaceAll(".", "*");
			}
		};

		StringEntry status = new StringEntry("", Color.RED, false);

		menus = new Menu[] {
			new Menu.Builder(false, 6, RelPos.LEFT,
				address,
				name,
				password,
				new BlankEntry(),
				new SelectEntry("minicraft.displays.multiplayer.join", () -> {
					Object[] parsed = MultiplayerClient.parseAddress(address.getUserInput());
					if (parsed == null) {
						menus[0].updateEntry(5, new StringEntry("minicraft.displays.multiplayer.invalid_address", Color.RED));
						return;
					}
					if (!name.isValid()) {
						menus[0].updateEntry(5, new StringEntry("minicraft.displays.multiplayer.invalid_name", Color.RED));
						return;
					}
					savedIP = address.getUserInput().trim();
					savedUsername = name.getUserInput();
					new Save(); // Remember the address and name.

					MultiplayerClient client = new MultiplayerClient((String) parsed[0], (Integer) parsed[1], password.getUserInput());
					client.connect();
					Game.setDisplay(new ConnectingDisplay(client));
				}) {
					@Override
					public void render(Screen screen, int x, int y, boolean isSelected) {
						Font.draw(toString(), screen, x, y, isSelected ? Color.GREEN : Color.CYAN);
					}
				},
				status
			)
				.setTitle("minicraft.displays.multiplayer.title")
				.createMenu()
		};
	}

	/**
	 * Shown while connecting to a host and downloading the world.
	 */
	public static class ConnectingDisplay extends Display {
		private final MultiplayerClient client;
		private final Ellipsis ellipsis = new SequentialEllipsis();

		public ConnectingDisplay(MultiplayerClient client) {
			super(true, false, new Menu.Builder(false, 0, RelPos.CENTER,
				new BlankEntry(), new BlankEntry(), new BlankEntry(),
				new SelectEntry("minicraft.displays.multiplayer.cancel", () -> {
					client.disconnect();
					Game.exitDisplay();
				})
			).createMenu());
			this.client = client;
		}

		@Override
		public void tick(InputHandler input) {
			super.tick(input);
			if (client.getState() == MultiplayerClient.State.CLOSED && Game.getDisplay() == this) {
				String error = client.getError();
				Game.exitDisplay();
				if (error != null)
					Game.setDisplay(new PopupDisplay(null, error));
			}
		}

		@Override
		public void render(Screen screen) {
			super.render(screen);
			String msg = client.getState() == MultiplayerClient.State.CONNECTING ?
				"minicraft.displays.multiplayer.connecting" : "minicraft.displays.multiplayer.loading";
			Font.drawCentered(Localization.getLocalized(msg) + ellipsis.updateAndGet(), screen, Screen.h / 2 - 20, Color.WHITE);
			Font.drawCentered(client.getAddress(), screen, Screen.h / 2 - 8, Color.GRAY);
		}
	}
}
