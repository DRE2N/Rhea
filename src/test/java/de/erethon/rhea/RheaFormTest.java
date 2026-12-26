package de.erethon.rhea;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class RheaFormTest {
    private static final Consumer<Player> CLICK = player -> { };

    private static RheaTemplate template(String actions, String slots, String outline) {
        StringBuilder slotJson = new StringBuilder();
        for (String slot : slots.isEmpty() ? new String[0] : slots.split(",")) {
            if (!slotJson.isEmpty()) slotJson.append(',');
            slotJson.append("{\"id\":\"").append(slot).append("\",\"placements\":[[]]}");
        }
        String json = """
                {"id":"page","namespace":"rhea","font":"rhea:ui","width":100,"height":0,"rows":[],"visuals":[],
                 "actions":[%s],"slots":[%s],"outline":[%s]}""".formatted(actions, slotJson, outline);
        return RheaTemplate.read(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }

    private static RheaForm form(RheaTemplate template, Map<String, Component> slots, List<String> actions, Map<String, Component> hovers) {
        Map<String, Consumer<Player>> bound = new HashMap<>();
        actions.forEach(id -> bound.put(id, CLICK));
        return RheaForm.of(template, Component.text("Window"), Component.text("Close"), slots, bound, hovers,
                Map.of("stock", new Rhea.Meter(0.42, NamedTextColor.AQUA)), Map.of(), false);
    }

    private static String plain(Component text) {
        return PlainTextComponentSerializer.plainText().serialize(text);
    }

    private static List<String> labels(RheaForm form) {
        return form.buttons().stream().map(button -> plain(button.label())).toList();
    }

    @Test
    void buttonsTakeTheirTextsAndComeInOrder() {
        RheaTemplate page = template("\"back\",\"tab\",\"row:0\",\"row:1\",\"page:next\",\"find\"", "name,detail,empty,arrow,note", """
                {"type":"action","id":"back","action":"back"},
                {"type":"label","text":"Window"},
                {"type":"action","id":"tab","action":"tab","nav":true},{"type":"label","text":"Home","action":"tab","nav":true},
                {"type":"slot","id":"note"},
                {"type":"visual","id":"stock"},
                {"type":"action","id":"row:0","action":"row:0"},{"type":"slot","id":"name","action":"row:0"},{"type":"slot","id":"detail","action":"row:0"},
                {"type":"action","id":"row:1","action":"row:1"},{"type":"slot","id":"empty","action":"row:1"},
                {"type":"action","id":"page:next","action":"page:next"},{"type":"slot","id":"arrow","action":"page:next"},
                {"type":"action","id":"find","action":"find","text":"Search"}""");
        RheaForm form = form(page, Map.of("name", Component.text("Mill"), "detail", Component.text("240 m"),
                "arrow", Component.text("›"), "note", Component.text("\uF801Two places")),
                List.of("back", "tab", "row:0", "row:1", "page:next", "find"), Map.of());
        assertEquals(List.of("Mill\n240 m", "Next page", "Search", "Home", "Back"), labels(form));
        assertEquals("Two places\n██████████ 42 %", plain(form.text()));
    }

    @Test
    void groupsNameTheirButtonsOrBecomeOneLine() {
        RheaTemplate page = template("\"a:0\",\"a:1\"", "label,on,off,value", """
                {"type":"slot","id":"label","group":0},
                {"type":"action","id":"a:0","action":"a:0","group":0},{"type":"slot","id":"on","action":"a:0","group":0},
                {"type":"action","id":"a:1","action":"a:1","group":0},{"type":"slot","id":"off","action":"a:1","group":0},
                {"type":"label","text":"Level","group":1},{"type":"slot","id":"value","group":1}""");
        RheaForm form = form(page, Map.of("label", Component.text("Hints"), "on", Component.text("On"),
                "off", Component.text("Off"), "value", Component.text("12")), List.of("a:0", "a:1"), Map.of());
        assertEquals(List.of("Hints: On", "Hints: Off"), labels(form));
        assertEquals("Level: 12", plain(form.text()));
    }

    @Test
    void longTextsStandAboveTheButtons() {
        RheaTemplate page = template("\"pick\"", "name,text", """
                {"type":"action","id":"pick","action":"pick"},{"type":"slot","id":"name","action":"pick"},{"type":"slot","id":"text","action":"pick"}""");
        String text = "A block at the last moment stops almost the whole hit.";
        RheaForm form = form(page, Map.of("name", Component.text("Planted Blade"), "text", Component.text(text)), List.of("pick"), Map.of());
        assertEquals(List.of("Planted Blade"), labels(form));
        assertEquals("Planted Blade\n" + text, plain(form.text()));
    }

    @Test
    void hoverTextsStayReachable() {
        RheaTemplate page = template("\"look\",\"use\",\"none\"", "a,b,c", """
                {"type":"action","id":"look","action":"look"},{"type":"slot","id":"a","action":"look"},
                {"type":"action","id":"use","action":"use"},{"type":"slot","id":"b","action":"use"},
                {"type":"action","id":"none","action":"none"},{"type":"slot","id":"c","action":"none"}""");
        RheaForm form = form(page, Map.of("a", Component.text("Stomp"), "b", Component.text("Equip"), "c", Component.text("Locked")),
                List.of("use"), Map.of("look", Component.text("Stuns"), "use", Component.text("Out of combat")));
        assertEquals(List.of("Stomp", "Equip", "Explanations"), labels(form));
        assertEquals("Locked", plain(form.text()));
        assertNull(form.buttons().getFirst().action());
        assertEquals("Stuns", plain(form.details(form.buttons().getFirst(), false, CLICK).text()));
        assertEquals("Equip\nOut of combat", plain(form.buttons().getLast().details()));
    }

    @Test
    void wrappedLinksBecomeOneButton() {
        ClickEvent link = ClickEvent.openUrl("https://erethon.de");
        Component word = Component.text("Old", NamedTextColor.AQUA).clickEvent(link);
        Component next = Component.text("Mill", NamedTextColor.AQUA).clickEvent(link);
        Map<String, Component> slots = RheaForm.join(Map.of("article", List.of(
                new Rhea.SlotLine(Component.text("See the ").append(word), 10),
                new Rhea.SlotLine(next, 10, true), new Rhea.SlotLine(Component.text("End"), 10))));
        RheaForm form = form(template("", "article", "{\"type\":\"slot\",\"id\":\"article\"}"), slots, List.of(), Map.of());
        assertEquals("See the Old Mill\nEnd", plain(form.text()));
        assertEquals(List.of("Old Mill"), labels(form));
        assertEquals(link, form.buttons().getFirst().link());
    }

    @Test
    void promptsShowEveryChoice() {
        List<RheaForm.Button> choices = new java.util.ArrayList<>();
        for (int i = 0; i < 9; i++) choices.add(new RheaForm.Button(Component.text("Choice " + i), null, CLICK, null));
        choices.add(new RheaForm.Button(Component.text("Sold out"), null, null, null));
        RheaForm form = RheaForm.prompt(Component.text("Window"), Component.text("Close"), Component.text("Title"),
                List.of(Component.text("Text")), choices, CLICK, true);
        assertEquals(10, form.buttons().size());
        assertEquals("Zurück", labels(form).getLast());
        assertNotNull(form.buttons().getLast().action());
        assertEquals("Title\nText\nSold out", plain(form.text()));
    }
}
