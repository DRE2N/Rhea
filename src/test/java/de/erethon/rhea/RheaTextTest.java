package de.erethon.rhea;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RheaTextTest {
    private static RheaText font() throws IOException {
        return new RheaText(Files.newInputStream(Path.of("examples/simple/assets/AlegreyaSans-Regular.ttf")), 15, 4);
    }

    @Test
    void wrapsStyledLinksWithoutLosingWords() throws IOException {
        RheaText font = font();
        Component article = Component.text("Read the ")
                .append(Component.text("field guide", TextColor.color(0xA9D8D7)).decorate(TextDecoration.BOLD)
                        .clickEvent(ClickEvent.openUrl("https://example.org")))
                .append(Component.text(" before heading out."));
        List<Rhea.SlotLine> lines = font.wrap(article, 74);

        assertTrue(lines.size() > 1);
        assertTrue(lines.stream().allMatch(line -> line.width() <= 74));
        assertEquals("Readthefieldguidebeforeheadingout.",
                lines.stream().map(line -> plain(line.content())).reduce("", String::concat).replace(" ", ""));
        assertTrue(lines.stream().anyMatch(line -> hasClick(line.content())));
    }

    @Test
    void shortensTextToSlotHeight() throws IOException {
        RheaText font = font();
        var slot = new RheaTemplate.Slot("greeting", 0, 0, 80, 18, null, "left", List.of(List.of(new RheaTemplate.Placement(1, "slot"))),
                "slot", "slot.ttf", 16, 4, 18);
        List<Rhea.SlotLine> lines = font.fit(Component.text("A long greeting for every traveller who opens the journal"), slot);

        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().width() <= slot.width());
        assertTrue(plain(lines.getFirst().content()).endsWith("…"));
    }

    @Test
    void measuresEveryCharacterOnItsOwn() throws IOException {
        RheaText font = font();
        String text = "AV To fi";

        assertEquals(text.codePoints().mapToDouble(c -> font.width(Character.toString(c), false)).sum(), font.width(text, false));
        assertEquals(6, font.width("\uE123", false));
    }

    @Test
    void measuresWholeFontPixelsLikeTheClient() throws IOException {
        RheaText font = new RheaText(Files.newInputStream(Path.of("examples/simple/assets/AlegreyaSans-Regular.ttf")), 46 / 3f, 4);
        RheaText rounded = new RheaText(Files.newInputStream(Path.of("examples/simple/assets/AlegreyaSans-Regular.ttf")), 15.25f, 4);

        double sum = 0;
        StringBuilder text = new StringBuilder();
        for (int character = ' '; character < 0x7F; character++) {
            double width = font.width(Character.toString(character), false);
            assertEquals(rounded.width(Character.toString(character), false), width);
            sum += width;
            text.appendCodePoint(character);
        }
        assertEquals(sum, font.width(text.toString(), false));
    }

    @Test
    void breaksLongWordsWhereTheNextCharacterNoLongerFits() throws IOException {
        RheaText font = font();
        String word = "Wanderstiefelschnürsenkelverkäuferin\uD83D\uDE00…".repeat(4);
        for (boolean bold : new boolean[]{false, true}) {
            List<Rhea.SlotLine> lines = font.wrap(Component.text(word).decoration(TextDecoration.BOLD, bold), 60);
            assertTrue(lines.size() > 4);
            int offset = 0;
            for (Rhea.SlotLine line : lines) {
                String text = plain(line.content());
                assertEquals(font.width(text, bold), line.width());
                assertTrue(line.width() <= 60);
                offset += text.length();
                if (offset < word.length()) assertTrue(font.width(text + Character.toString(word.codePointAt(offset)), bold) > 60);
            }
            assertEquals(word, lines.stream().map(line -> plain(line.content())).reduce("", String::concat));
        }
    }

    @Test
    void placesAlignedBlocksByTheirLineCount() {
        var one = new RheaTemplate.Placement(2, "slot");
        var first = new RheaTemplate.Placement(1, "slot_shift_p3");
        var second = new RheaTemplate.Placement(3, "slot_shift_m2_5");
        var slot = new RheaTemplate.Slot("status", 0, 0, 80, 36, null, "center", List.of(List.of(one), List.of(first, second)),
                "slot", "slot.ttf", 16, 4, 18);

        assertEquals(List.of(one), slot.placements(1));
        assertEquals(List.of(first, second), slot.placements(2));
    }

    private static String plain(Component component) {
        StringBuilder result = new StringBuilder();
        if (component instanceof TextComponent text) result.append(text.content());
        for (Component child : component.children()) result.append(plain(child));
        return result.toString();
    }

    private static boolean hasClick(Component component) {
        if (component.clickEvent() != null) return true;
        return component.children().stream().anyMatch(RheaTextTest::hasClick);
    }
}
