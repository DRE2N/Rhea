package de.erethon.rhea;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.metadata.MetadataValue;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The windows a player came through, so a page can lead back to the one before.
 *
 * <p>Every plugin bundles its own relocated copy of Rhea, and a menu of one plugin opens pages of others.
 * The trail therefore lives in the player's metadata and only holds JDK types.
 */
final class RheaTrail {
    /** How long after a click a page still counts as opened by it. Pages may load their data first. */
    static final long LINK_MILLIS = 5000;
    private static final long SHOW_MILLIS = 1000;
    private static final String KEY = "rhea:trail";

    private static boolean listening;

    private final Map<String, Object> state;

    RheaTrail(Map<String, Object> state) {
        this.state = state;
    }

    @SuppressWarnings("unchecked")
    static RheaTrail of(Plugin plugin, Player player) {
        for (MetadataValue value : player.getMetadata(KEY)) {
            if (value.value() instanceof Map<?, ?> state) return new RheaTrail((Map<String, Object>) state);
        }
        if (!listening) {
            listening = true;
            plugin.getServer().getPluginManager().registerEvents(new Cleanup(plugin), plugin);
        }
        Map<String, Object> state = new HashMap<>();
        player.setMetadata(KEY, new FixedMetadataValue(plugin, state));
        return new RheaTrail(state);
    }

    /** Remembers that the player clicked something, which links the next window to the current one. */
    void click(long now) {
        state.put("clicked", now);
        leave();
    }

    /** @return stands for the window the player looks at, null if they closed it or clicked on something in it */
    Object view() {
        return state.get("view");
    }

    /** Remembers that the current window is not in front any more. */
    void leave() {
        state.remove("view");
    }

    /** Replaces what opens the current window again, without a new step. */
    void update(Consumer<Player> reopen) {
        List<Map.Entry<String, Consumer<Player>>> steps = steps();
        if (!steps.isEmpty()) steps.addLast(Map.entry(steps.removeLast().getKey(), reopen));
    }

    /** Whether the client may not have shown the window yet. */
    boolean justShown(long now) {
        return state.get("shown") instanceof Long time && now - time < SHOW_MILLIS;
    }

    /** Adds a window. One that is already on the trail is returned to, one that nothing led to starts a new trail. */
    void enter(String route, Consumer<Player> reopen, long now) {
        List<Map.Entry<String, Consumer<Player>>> steps = steps();
        boolean refreshed = !steps.isEmpty() && steps.getLast().getKey().equals(route) && recent("shown", now);
        if (recent("clicked", now) || refreshed) {
            for (int i = 0; i < steps.size(); i++) {
                if (steps.get(i).getKey().equals(route)) {
                    steps.subList(i, steps.size()).clear();
                    break;
                }
            }
        } else {
            steps.clear();
        }
        steps.add(Map.entry(route, reopen));
        state.remove("clicked");
        state.put("shown", now);
        state.put("view", new Object());
    }

    /** Leaves the current window.
     * @return what opens the window before it, or null if there is none
     */
    Consumer<Player> back(long now) {
        List<Map.Entry<String, Consumer<Player>>> steps = steps();
        if (!steps.isEmpty()) steps.removeLast();
        state.remove("clicked");
        state.put("shown", now);
        leave();
        return steps.isEmpty() ? null : steps.getLast().getValue();
    }

    void clear() {
        state.clear();
    }

    private boolean recent(String key, long now) {
        return state.get(key) instanceof Long time && now - time < LINK_MILLIS;
    }

    private record Cleanup(Plugin plugin) implements Listener {
        @EventHandler
        private void onQuit(PlayerQuitEvent event) {
            event.getPlayer().removeMetadata(KEY, plugin);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map.Entry<String, Consumer<Player>>> steps() {
        return (List<Map.Entry<String, Consumer<Player>>>) state.computeIfAbsent("steps", ignored -> new ArrayList<>());
    }
}
