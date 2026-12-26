package de.erethon.rhea;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RheaTrailTest {
    private static final Consumer<Player> MENU = player -> { }, LEDGER = player -> { }, DETAIL = player -> { };

    private final Map<String, Object> state = new HashMap<>();
    private final RheaTrail trail = new RheaTrail(state);

    @Test
    void aPageOpenedDirectlyHasNothingBeforeIt() {
        trail.enter("ledger", LEDGER, 0);
        assertNull(trail.back(100));
    }

    @Test
    void clicksLeadBackStepByStep() {
        trail.enter("menu", MENU, 0);
        trail.click(60_000);
        trail.enter("ledger", LEDGER, 61_000);
        trail.click(90_000);
        trail.enter("detail", DETAIL, 90_000);
        assertSame(LEDGER, trail.back(200_000));
        trail.enter("ledger", LEDGER, 200_100);
        assertSame(MENU, trail.back(300_000));
        trail.enter("menu", MENU, 300_000);
        assertNull(trail.back(300_100));
    }

    @Test
    void tabsAndRefreshesOfOneRouteAreOneStep() {
        trail.enter("menu", MENU, 0);
        trail.click(10_000);
        trail.enter("ledger", LEDGER, 10_000);
        trail.click(20_000);
        trail.enter("ledger", DETAIL, 20_000);
        trail.enter("ledger", LEDGER, 20_500);
        assertSame(MENU, trail.back(30_000));
    }

    @Test
    void aLinkToAnEarlierPageDoesNotMakeALoop() {
        trail.enter("menu", MENU, 0);
        trail.click(1);
        trail.enter("ledger", LEDGER, 1);
        trail.click(2);
        trail.enter("detail", DETAIL, 2);
        trail.click(3);
        trail.enter("ledger", LEDGER, 3);
        assertSame(MENU, trail.back(4));
    }

    @Test
    void aCommandStartsANewTrail() {
        trail.enter("menu", MENU, 0);
        trail.click(1);
        trail.enter("ledger", LEDGER, 1);
        trail.enter("ledger", LEDGER, 60_000);
        assertNull(trail.back(60_001));
    }

    @Test
    void otherCopiesOfRheaShareTheTrail() {
        trail.enter("menu", MENU, 0);
        trail.click(1);
        RheaTrail other = new RheaTrail(state);
        other.enter("ledger", LEDGER, 2);
        assertSame(MENU, other.back(3));
    }

    @Test
    void clicksAndNewWindowsReplaceTheView() {
        trail.enter("menu", MENU, 0);
        Object first = trail.view();
        assertNotNull(first);
        trail.update(LEDGER);
        assertSame(first, trail.view());
        trail.click(100);
        assertNull(trail.view());
        trail.enter("detail", DETAIL, 200);
        assertNotSame(first, trail.view());
        assertSame(LEDGER, trail.back(300));
        assertNull(trail.view());
    }

    @Test
    void closingAWindowEndsItsView() {
        trail.enter("menu", MENU, 0);
        assertTrue(trail.justShown(500));
        assertFalse(trail.justShown(5000));
        trail.clear();
        assertNull(trail.view());
    }
}
