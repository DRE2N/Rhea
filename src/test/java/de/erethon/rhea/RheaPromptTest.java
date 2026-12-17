package de.erethon.rhea;

import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RheaPromptTest {

    @Test
    void choicesFitOnePageUntilSix() {
        assertEquals(0, RheaPrompt.shown(0, 0));
        assertEquals(6, RheaPrompt.shown(6, 0));
    }

    @Test
    void longerListsKeepTheLastPlaceForMore() {
        assertEquals(6, RheaPrompt.shown(7, 0));
        assertEquals(3, RheaPrompt.shown(7, 5));
        assertEquals(6, RheaPrompt.shown(10, 5));
    }

    @Test
    void pagesLoseNoTextAndNeverStartBlank() {
        // Widths 1..n mark text lines, 0 marks a blank line.
        List<Rhea.SlotLine> lines = IntStream.of(1, 2, 0, 3, 4, 5, 0, 6)
                .mapToObj(width -> new Rhea.SlotLine(Component.empty(), width)).toList();
        List<List<Integer>> pages = RheaPrompt.paginate(lines, 3).stream()
                .map(page -> page.stream().map(line -> (int) line.width()).toList()).toList();
        assertEquals(List.of(List.of(1, 2), List.of(3, 4, 5), List.of(6)), pages);
    }

    @Test
    void emptyTextStillGivesOnePage() {
        assertEquals(List.of(List.of()), RheaPrompt.paginate(List.of(), 5));
    }
}
