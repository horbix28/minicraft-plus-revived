package minicraft.entity.mob;

import minicraft.core.Game;
import minicraft.entity.Direction;
import minicraft.entity.ItemEntity;
import minicraft.entity.furniture.Tnt;
import minicraft.gfx.Color;
import minicraft.gfx.Font;
import minicraft.gfx.Screen;
import minicraft.network.MultiplayerServer;
import org.jetbrains.annotations.Nullable;


/**
 * A player controlled by another game instance.
 * <p>
 * On the host, every connected client is represented by a RemotePlayer that mirrors the
 * client's position and is used to execute the client's world interactions. Damage and picked
 * up items are forwarded to the client, which owns its own health and inventory.
 * <p>
 * On a client, other players (including the host) are shown as RemotePlayers, which are only rendered.
 */
public class RemotePlayer extends Player {
	public final String username;

	/** Only set on the host: the network session of the client controlling this player. */
	@Nullable
	public final MultiplayerServer.Session session;

	public RemotePlayer(String username, @Nullable MultiplayerServer.Session session) {
		super(null, Game.input);
		this.username = username;
		this.session = session;
	}

	@Override
	public void tick() {
		// Remote players are controlled by their own game instance; only cool-downs are advanced here.
		tickTime++;
		if (getHurtTime() > 0) hurtTime--;
		if (attackTime > 0) {
			attackTime--;
			if (attackTime == 0) attackItem = null;
		}
	}

	@Override
	public void render(Screen screen) {
		super.render(screen);
		int textWidth = Font.textWidth(username);
		int tx = x - textWidth / 2;
		int ty = y - 22;
		Font.draw(username, screen, tx + 1, ty + 1, Color.BLACK);
		Font.draw(username, screen, tx, ty, Color.WHITE);
	}

	@Override
	public void hurt(Mob mob, int damage, Direction attackDir) {
		if (mob instanceof Player) return; // No friendly fire.
		super.hurt(mob, damage, attackDir);
	}

	@Override
	protected void doHurt(int damage, Direction attackDir) {
		if (session == null) return; // Pure mirror on clients; the owning game handles damage.
		if (Game.isMode("minicraft.settings.mode.creative") || hurtTime > 0) return;
		session.sendHurt(damage, attackDir, 0);
		hurtTime = 30; // Avoids flooding the client until its state arrives.
	}

	@Override
	public void onExploded(Tnt tnt, int dmg) {
		if (session == null) return;
		session.sendHurt(dmg, Direction.NONE, dmg * 2);
	}

	@Override
	public void pickupItem(ItemEntity itemEntity) {
		if (session == null) return;
		if (itemEntity.isRemoved()) return;
		session.giveItem(itemEntity.item);
		session.sendSound("pickup");
		itemEntity.remove();
	}

	@Override
	public void die() {
		// Death is handled by the owning game instance.
	}

	@Override
	public String toString() {
		return "RemotePlayer[" + username + "]";
	}
}
