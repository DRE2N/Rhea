package de.erethon.rhea;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

class RheaTipTest {
    private static final RheaTemplate TEMPLATE = new RheaTemplate("page", "rhea", "rhea:ui", 100, 9, List.of(), List.of(), List.of(),
            List.of(), null, List.of(), Map.of("bread", "\uE000"), List.of(), new RheaTemplate.Tooltip(9, 4), "");

    @Test
    void plainTextKeepsEverythingButTheMeter() {
        Component plain = RheaTip.of(Component.text("Bread")).icon("bread", NamedTextColor.RED).meter(.5, NamedTextColor.RED)
                .value(Component.text("Stock"), Component.text("12")).text(Component.text("Shortage")).plain();
        assertEquals("Bread\nStock: 12\nShortage", PlainTextComponentSerializer.plainText().serialize(plain));
    }

    @Test
    void meterFillsItsShareOfTheTrack() {
        List<Component> lines = RheaTip.of(Component.text("Bread")).meter(.5, NamedTextColor.RED)
                .lines(TEMPLATE, kind -> font());
        assertEquals(2, lines.size());
        // The narrowest card is 96 pixels wide: a full track, the way back, then half of it.
        String text = PlainTextComponentSerializer.plainText().serialize(lines.get(1));
        assertEquals(96 + 48, text.chars().filter(glyph -> glyph >= 0xF800 && glyph < 0xF806).map(glyph -> 1 << glyph - 0xF800).sum());
    }

    @Test
    void unknownIconsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> RheaTip.of(Component.text("Bread")).icon("cake", NamedTextColor.RED)
                .lines(TEMPLATE, kind -> font()));
    }

    @Test
    void meterPartsStayInsideTheMeter() {
        Rhea.Span span = new Rhea.Span(.8, 1.7, NamedTextColor.RED);
        assertEquals(1, span.to());
        assertEquals(List.of(new Rhea.Span(0, .4, NamedTextColor.RED)), new Rhea.Meter(.4, NamedTextColor.RED).spans());
    }

    private static RheaText font() {
        try {
            return new RheaText(new FileInputStream("examples/simple/assets/AlegreyaSans-Regular.ttf"), 9, 4);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @Test
    void cardsWithTheSameContentAreEqual() {
        RheaTip first = RheaTip.of(Component.text("Bread")).icon("bread", NamedTextColor.RED).meter(.5, NamedTextColor.RED);
        RheaTip same = RheaTip.of(Component.text("Bread")).icon("bread", NamedTextColor.RED).meter(.5, NamedTextColor.RED);
        org.junit.jupiter.api.Assertions.assertEquals(first.content(), same.content());
        org.junit.jupiter.api.Assertions.assertNotEquals(first.content(), same.meter(.6, NamedTextColor.RED).content());
    }
}
