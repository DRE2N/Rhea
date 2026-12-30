package de.erethon.rhea;

import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class RheaClicksTest {
    private final UUID id = UUID.randomUUID();
    private final Player player = player(id);
    private final List<ClickCallback<Audience>> callbacks = new ArrayList<>();
    private final List<String> done = new ArrayList<>();
    private long now = 1_000_000;
    private final RheaClicks clicks = new RheaClicks(callback -> {
        callbacks.add(callback);
        return ClickEvent.suggestCommand(String.valueOf(callbacks.size() - 1));
    }, () -> now);

    private static Player player(UUID id) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class}, (proxy, method, arguments) ->
                switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "toString" -> id.toString();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /** Shows a page whose actions are called {@code name:action}. */
    private List<ClickEvent> show(String name, String... actions) {
        RheaClicks.Page page = clicks.prepare(id);
        List<ClickEvent> events = new ArrayList<>();
        for (String action : actions) events.add(page.click(action, clicked -> done.add(name + ":" + action)));
        clicks.shown(page);
        return events;
    }

    private void click(ClickEvent event, Player by) {
        callbacks.get(Integer.parseInt(((ClickEvent.Payload.Text) event.payload()).value())).accept(by);
    }

    private void click(ClickEvent event) {
        click(event, player);
    }

    @Test
    void everythingWithTheSameActionSharesOneCallback() {
        List<ClickEvent> page = show("a", "open", "open", "sell", "open");
        assertEquals(2, callbacks.size());
        assertSame(page.get(0), page.get(3));
        click(page.get(1));
        click(page.get(2));
        assertEquals(List.of("a:open", "a:sell"), done);
    }

    @Test
    void anOpenPageKeepsWorking() {
        ClickEvent open = show("a", "open").getFirst();
        for (int hour = 0; hour < 11; hour++) {
            now += 60 * 60 * 1000;
            click(open);
        }
        assertEquals(11, done.size());
    }

    @Test
    void aDoubleClickCountsOnce() {
        ClickEvent buy = show("a", "buy").getFirst();
        click(buy);
        now += 200;
        click(buy);
        assertEquals(1, done.size());
        now += 500;
        click(buy);
        assertEquals(2, done.size());
    }

    @Test
    void onlyTheViewerCanClick() {
        click(show("a", "open").getFirst(), player(UUID.randomUUID()));
        assertEquals(List.of(), done);
    }

    @Test
    void aClickOnItsWayStillReachesTheOldPage() {
        ClickEvent old = show("a", "open").getFirst();
        ClickEvent current = show("b", "open").getFirst();
        assertNotEquals(old, current);
        now += 300;
        click(old);
        click(current);
        assertEquals(List.of("a:open", "b:open"), done);
    }

    @Test
    void aLivePageNeedsOnlyAFewCallbacks() {
        for (int second = 0; second < 3600; second++) {
            click(show("a" + second, "open", "sell").getFirst());
            now += 1000;
        }
        assertEquals(3600, done.size());
        assertEquals("a3599:open", done.getLast());
        assertEquals(22, callbacks.size());
    }

    @Test
    void callbacksAreNotUsedAgainForeverAsPaperForgetsThem() {
        show("a", "open");
        now += RheaClicks.REUSE_MILLIS;
        show("b", "open");
        now += RheaClicks.GRACE_MILLIS;
        show("c", "open");
        assertEquals(3, callbacks.size());
    }

    @Test
    void aClosedPageForgetsItsActions() {
        RheaClicks.Page page = clicks.prepare(id);
        ClickEvent open = page.click("open", clicked -> done.add("open"));
        AtomicReference<String> kept = page.keep("form");
        clicks.shown(page);
        clicks.close(id);
        click(open);
        assertEquals(List.of(), done);
        assertNull(kept.get());
    }

    @Test
    void aPlayerWhoLeftIsForgotten() {
        ClickEvent open = show("a", "open").getFirst();
        clicks.quit(id);
        click(open);
        assertEquals(List.of(), done);
    }

    @Test
    void aPageThatCouldNotBeShownLeavesTheOpenOneAlone() {
        ClickEvent open = show("a", "open").getFirst();
        now += 60_000;
        RheaClicks.Page broken = clicks.prepare(id);
        ClickEvent never = broken.click("open", clicked -> done.add("broken"));
        clicks.discard(broken);
        now += 60_000;
        click(open);
        click(never);
        assertEquals(List.of("a:open"), done);
        show("b", "open");
        assertEquals(2, callbacks.size());
    }

    @Test
    void theNextPageMayHaveMoreActions() {
        show("a", "open");
        show("b", "open");
        now += RheaClicks.GRACE_MILLIS;
        List<ClickEvent> page = show("c", "one", "two", "three");
        page.forEach(this::click);
        assertEquals(List.of("c:one", "c:two", "c:three"), done);
        assertEquals(4, callbacks.size());
    }
}
