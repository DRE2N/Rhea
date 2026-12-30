package de.erethon.rhea;

import org.bukkit.Bukkit;
import org.bukkit.Input;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerInputEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Keeps open pages up to date. Every page is built again once a second, but only sent if something on it changed.
 * Each player has their own tick within that second, so many open pages don't all fall on the same one.
 *
 * <p>The client reports the close button and Escape, and every click. What else can take a page away is noticed by
 * the player doing something that is impossible while a window is open.
 */
final class RheaLive implements Listener {
    static final int TICKS = 20;

    /** @param view the window on the trail, which is another one as soon as the player leaves the page */
    private record Page(Object view, Object content, Consumer<Player> reopen) { }

    private final Plugin plugin;
    private final Map<UUID, Page> pages = new HashMap<>();
    private BukkitTask task;
    private int tick;
    private boolean listening;
    /** The player whose page is being built again right now. */
    private UUID updating;
    private boolean built;

    RheaLive(Plugin plugin) {
        this.plugin = plugin;
    }

    /** Follows a page that was just sent.
     * @param content everything that can be seen on it
     */
    void follow(Player player, Object content, Consumer<Player> reopen) {
        pages.put(player.getUniqueId(), new Page(RheaTrail.of(plugin, player).view(), content, reopen));
        if (!listening) {
            listening = true;
            Bukkit.getPluginManager().registerEvents(this, plugin);
        }
        if (task == null) task = Bukkit.getScheduler().runTaskTimer(plugin, this::update, 1, 1);
    }

    /** Whether this page is only built to look for changes. */
    boolean isUpdating(Player player) {
        return player.getUniqueId().equals(updating);
    }

    /** @return whether the player sees exactly this already */
    boolean isUnchanged(Player player, Object content) {
        built = true;
        Page page = pages.get(player.getUniqueId());
        return page != null && page.content().equals(content);
    }

    static boolean isDue(UUID id, int tick) {
        return Math.floorMod(id.hashCode(), TICKS) == tick;
    }

    private void update() {
        tick = (tick + 1) % TICKS;
        List<UUID> due = null;
        for (UUID id : pages.keySet()) {
            if (!isDue(id, tick)) continue;
            if (due == null) due = new ArrayList<>();
            due.add(id);
        }
        if (due != null) due.forEach(this::updatePage);
        if (pages.isEmpty()) {
            task.cancel();
            task = null;
        }
    }

    private void updatePage(UUID id) {
        Page page = pages.get(id);
        if (page == null) return;
        Player player = Bukkit.getPlayer(id);
        if (player == null || page.view() != RheaTrail.of(plugin, player).view()) {
            pages.remove(id);
            return;
        }
        updating = id;
        built = false;
        try {
            page.reopen().accept(player);
        } catch (RuntimeException ex) {
            built = false;
            plugin.getLogger().log(Level.WARNING, "Could not update a page", ex);
        } finally {
            updating = null;
        }
        // The page may not be there for the player any more
        if (!built) pages.remove(id);
    }

    private void leave(Player player) {
        if (pages.remove(player.getUniqueId()) != null) RheaTrail.of(plugin, player).leave();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    private void onInventory(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player player) leave(player);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    private void onDeath(PlayerDeathEvent event) {
        leave(event.getPlayer());
    }

    /** Movement keys do nothing while a window is open. The first moment may still be from before. */
    @EventHandler
    private void onInput(PlayerInputEvent event) {
        Input input = event.getInput();
        if ((input.isForward() || input.isBackward() || input.isLeft() || input.isRight() || input.isJump())
                && !RheaTrail.of(plugin, event.getPlayer()).justShown(System.currentTimeMillis())) leave(event.getPlayer());
    }
}
