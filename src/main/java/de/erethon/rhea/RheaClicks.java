package de.erethon.rhea;

import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * What the clicks on the pages of each player do.
 *
 * <p>Paper keeps every click callback for hours, as it can't know whether the player still sees it. The callbacks of a
 * page therefore only know a link, which forgets its action after the page is gone. Later pages use the same links again.
 */
final class RheaClicks {
    /** How long a click on a page may still be on its way after another page replaced it. */
    static final long GRACE_MILLIS = 10_000;
    /** A second click on the same action this soon is a double click. */
    static final long REPEAT_MILLIS = 500;
    /** Paper forgets the callbacks after twelve hours, and a page may stay open for long. */
    static final long REUSE_MILLIS = 6 * 60 * 60 * 1000;

    private static final long OPEN = Long.MAX_VALUE;

    private final Function<ClickCallback<Audience>, ClickEvent> events;
    private final LongSupplier clock;
    private final Map<UUID, List<Page>> players = new HashMap<>();

    /** @param events registers a callback that can be used any number of times */
    RheaClicks(Function<ClickCallback<Audience>, ClickEvent> events, LongSupplier clock) {
        this.events = events;
        this.clock = clock;
    }

    /** Starts a page. The one before stays as it is until {@link #shown}. */
    synchronized Page prepare(UUID player) {
        long now = clock.getAsLong();
        List<Page> pages = players.computeIfAbsent(player, ignored -> new ArrayList<>());
        Page free = null;
        for (Page page : pages) {
            if (page.left == OPEN || now - page.left < GRACE_MILLIS) continue;
            page.release();
            if (now - page.created < REUSE_MILLIS) free = page;
        }
        Page last = free;
        pages.removeIf(page -> page == last || page.left != OPEN && now - page.created >= REUSE_MILLIS && now - page.left >= GRACE_MILLIS);
        return free != null ? free : new Page(player, now);
    }

    /** The player sees this page now, and none of the others. */
    synchronized void shown(Page page) {
        List<Page> pages = players.computeIfAbsent(page.player, ignored -> new ArrayList<>());
        leave(pages);
        page.left = OPEN;
        pages.add(page);
    }

    /** The page could not be shown after all. */
    synchronized void discard(Page page) {
        page.release();
        page.left = clock.getAsLong() - GRACE_MILLIS; // nobody has seen it
        players.computeIfAbsent(page.player, ignored -> new ArrayList<>()).add(page);
    }

    /** The player closed the page. */
    synchronized void close(UUID player) {
        List<Page> pages = players.getOrDefault(player, List.of());
        leave(pages);
        pages.forEach(Page::release);
    }

    synchronized void quit(UUID player) {
        List<Page> pages = players.remove(player);
        if (pages != null) pages.forEach(Page::release);
    }

    private void leave(List<Page> pages) {
        for (Page page : pages) if (page.left == OPEN) page.left = clock.getAsLong();
    }

    /** The clicks of one page. Everything that leads to the same action shares a callback. */
    final class Page {
        private final UUID player;
        private final long created;
        private final List<Link> links = new ArrayList<>();
        private final Map<String, Link> actions = new HashMap<>();
        private final List<AtomicReference<?>> kept = new ArrayList<>();
        private long left = OPEN;

        private Page(UUID player, long created) {
            this.player = player;
            this.created = created;
        }

        /** @param id one callback is made for each ID */
        ClickEvent click(String id, Consumer<Player> action) {
            Link link = actions.get(id);
            if (link == null) {
                if (actions.size() == links.size()) links.add(new Link());
                link = links.get(actions.size());
                actions.put(id, link);
                link.last = 0;
            }
            link.action = action;
            return link.event;
        }

        /** Keeps something for a callback of the page's own until the page is gone, then the reference is empty. */
        <T> AtomicReference<T> keep(T value) {
            AtomicReference<T> reference = new AtomicReference<>(value);
            kept.add(reference);
            return reference;
        }

        UUID player() { return player; }

        private void release() {
            actions.values().forEach(link -> link.action = null);
            actions.clear();
            kept.forEach(reference -> reference.set(null));
            kept.clear();
        }

        private final class Link implements ClickCallback<Audience> {
            private final ClickEvent event = events.apply(this);
            private volatile Consumer<Player> action;
            private volatile long last;

            @Override
            public void accept(Audience audience) {
                Consumer<Player> action = this.action;
                if (action == null || !(audience instanceof Player clicked) || !clicked.getUniqueId().equals(player)) return;
                long now = clock.getAsLong();
                if (now - last < REPEAT_MILLIS) return;
                last = now;
                action.accept(clicked);
            }
        }
    }
}
