package de.erethon.rhea;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RheaLiveTest {
    @Test
    void everyPageIsUpdatedOnceASecond() {
        for (int i = 0; i < 1000; i++) {
            UUID id = UUID.randomUUID();
            assertEquals(1, IntStream.range(0, RheaLive.TICKS).filter(tick -> RheaLive.isDue(id, tick)).count());
        }
    }

    @Test
    void openPagesAreSpreadOverTheSecond() {
        long busyTicks = IntStream.range(0, RheaLive.TICKS)
                .filter(tick -> IntStream.range(0, 1000).anyMatch(i -> RheaLive.isDue(new UUID(i * 0x9E3779B97F4A7C15L, i), tick))).count();
        assertTrue(busyTicks > RheaLive.TICKS / 2);
    }
}
