package de.erethon.rhea;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status;
import org.bukkit.plugin.Plugin;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A page as plain text with buttons below. Bedrock players get it instead of the painted page, because their game has
 * neither the fonts the pages are painted with nor clickable text. So do players whose resource pack did not load.
 * @param body paragraphs in reading order
 */
record RheaForm(Component title, Component closeLabel, List<Component> body, List<Button> buttons) {
    /** The longest second line on a button before the text moves above the buttons. */
    private static final int SECOND_LINE = 40;
    private static final Pattern READABLE = Pattern.compile("[\\p{L}\\p{N}]");
    // Plugins put icons of the resource pack into the private use area.
    private static final Pattern ICONS = Pattern.compile("[\\uE000-\\uF8FF]");
    private static final String BARS = " ▁▂▃▄▅▆▇█";

    RheaForm {
        body = List.copyOf(body);
        buttons = List.copyOf(buttons);
    }

    /**
     * A button with an action or a link. With neither, it opens its details and options.
     * @param details explanation that the painted page shows on hover, or null
     * @param name heading of the details, or null for the first line of the label
     * @param options buttons below the details
     */
    record Button(Component label, Component details, Consumer<Player> action, ClickEvent link, Component name, List<Button> options) {
        Button(Component label, Component details, Consumer<Player> action, ClickEvent link) {
            this(label, details, action, link, null, List.of());
        }

        Component heading() {
            return name == null ? firstLine(label) : name;
        }
    }

    /** Actions that are the options of one setting. {@code chosen} is the index of the current one, or -1. */
    record Choice(List<String> ids, int chosen) {
        Choice {
            ids = List.copyOf(ids);
        }
    }

    /** Whether the player cannot see painted pages. */
    static boolean wantedBy(Player player) {
        return packMissing(player) || bedrock(player);
    }

    /** Without any status the server sent no pack. The player may have installed it by hand, so that does not count. */
    private static boolean packMissing(Player player) {
        Status status = player.getResourcePackStatus();
        return status != null && status != Status.SUCCESSFULLY_LOADED;
    }

    /** Whether the player plays Bedrock Edition. */
    static boolean bedrock(Player player) {
        UUID id = player.getUniqueId();
        if (id.getMostSignificantBits() == 0) return true;
        // Players who linked a Java account keep its ID. Every plugin bundles Rhea, so none has to depend on Floodgate.
        Plugin floodgate = Bukkit.getServer() == null ? null : Bukkit.getPluginManager().getPlugin("floodgate");
        if (floodgate == null || !floodgate.isEnabled()) return false;
        try {
            Class<?> api = Class.forName("org.geysermc.floodgate.api.FloodgateApi", true, floodgate.getClass().getClassLoader());
            return (boolean) api.getMethod("isFloodgatePlayer", UUID.class).invoke(api.getMethod("getInstance").invoke(null), id);
        } catch (ReflectiveOperationException ex) {
            return false;
        }
    }

    static boolean german(Player player) {
        return player.locale().getLanguage().equals("de");
    }

    /** Undoes the wrapping of measured lines. */
    static Map<String, Component> join(Map<String, List<Rhea.SlotLine>> slots) {
        Map<String, Component> texts = new HashMap<>();
        slots.forEach((id, lines) -> {
            Component text = Component.empty();
            for (int i = 0; i < lines.size(); i++) {
                if (i > 0) text = text.append(lines.get(i).wrapped() ? Component.space() : Component.newline());
                text = text.append(lines.get(i).content());
            }
            texts.put(id, text);
        });
        return texts;
    }

    static RheaForm of(RheaTemplate template, Component title, Component closeLabel, Map<String, Component> slots,
                       Map<String, Consumer<Player>> actions, Map<String, Component> hovers, List<Choice> choices,
                       Map<String, Rhea.Meter> meters, Map<String, Rhea.BarSeries> charts, boolean german) {
        List<RheaTemplate.Item> items = template.items();
        Map<String, List<Component>> actionTexts = new LinkedHashMap<>();
        Map<Integer, List<Component>> groupTexts = new HashMap<>();
        Set<Integer> groupsWithButtons = new HashSet<>();
        Set<String> withSlots = new HashSet<>();
        for (RheaTemplate.Item item : items) {
            String action = action(template, item);
            if (item.type().equals("action") && item.group() != null) groupsWithButtons.add(item.group());
            if (item.type().equals("slot") && action != null) withSlots.add(action);
            Component text = text(item, slots);
            if (text == null) continue;
            if (action != null) actionTexts.computeIfAbsent(action, ignored -> new ArrayList<>()).add(text);
            else if (item.group() != null) groupTexts.computeIfAbsent(item.group(), ignored -> new ArrayList<>()).add(text);
        }

        List<Component> body = new ArrayList<>();
        List<Button> buttons = new ArrayList<>();
        List<Button> navigation = new ArrayList<>();
        List<Button> links = new ArrayList<>();
        Set<Integer> shownGroups = new HashSet<>();
        Map<String, Choice> choiceOf = new HashMap<>();
        for (Choice choice : choices) {
            if (choice.ids().stream().filter(actions::containsKey).count() == choice.ids().size())
                choice.ids().forEach(id -> choiceOf.put(id, choice));
        }
        Set<Choice> shownChoices = new HashSet<>();
        String window = plain(title);
        for (RheaTemplate.Item item : items) {
            String action = action(template, item);
            switch (item.type()) {
                case "action" -> {
                    if (item.id().equals(Rhea.BACK)) continue;
                    List<Component> texts = actionTexts.getOrDefault(item.id(), List.of());
                    Component details = hovers.get(item.id());
                    if (!actions.containsKey(item.id()) && details == null) {
                        List<Component> readable = texts.stream().filter(RheaForm::readable).toList();
                        if (!readable.isEmpty()) body.add(line(readable, " · "));
                        continue;
                    }
                    // The page left this row empty.
                    if (texts.isEmpty() && withSlots.contains(item.id())) continue;
                    List<Component> group = item.group() == null ? List.of() : groupTexts.getOrDefault(item.group(), List.of());
                    if (choiceOf.get(item.id()) instanceof Choice choice) {
                        if (shownChoices.add(choice))
                            (item.nav() ? navigation : buttons).add(choice(choice, group, actionTexts, actions, hovers, german));
                        continue;
                    }
                    Component label = label(item, texts, details, group, body, german);
                    (item.nav() ? navigation : buttons).add(new Button(label, details, actions.get(item.id()), null));
                }
                case "area" -> {
                    Component details = hovers.get(item.id());
                    if (details == null || !actions.containsKey(item.id())) continue;
                    // Its name and the most important line. The rest is on the page behind it.
                    String[] lines = plain(details).split("\n", 3);
                    buttons.add(new Button(Component.text(lines.length < 2 ? lines[0] : lines[0] + "\n" + lines[1]), null, actions.get(item.id()), null));
                }
                case "visual" -> {
                    // Without its button nobody could tell what the meter stands for.
                    if (action != null) continue;
                    if (meters.get(item.id()) instanceof Rhea.Meter meter) body.add(meter(meter));
                    if (charts.get(item.id()) instanceof Rhea.BarSeries chart) body.addAll(chart(chart));
                }
                default -> {
                    if (action != null) continue;
                    if (item.group() != null) {
                        // The name of a row is already on each of its buttons.
                        if (groupsWithButtons.contains(item.group()) || !shownGroups.add(item.group())) continue;
                        if (groupTexts.get(item.group()) instanceof List<Component> texts) body.add(line(texts, ": "));
                        continue;
                    }
                    Component text = text(item, slots);
                    if (text == null || plain(text).equals(window)) continue;
                    links(text, links);
                    body.add(text);
                }
            }
        }
        buttons.addAll(links);
        buttons.addAll(navigation);
        return finish(title, closeLabel, body, buttons, actions.get(Rhea.BACK), german);
    }

    /** One button that shows the current option. It switches between two options and lists more of them. */
    private static Button choice(Choice choice, List<Component> group, Map<String, List<Component>> texts,
                                 Map<String, Consumer<Player>> actions, Map<String, Component> hovers, boolean german) {
        List<Component> names = new ArrayList<>();
        for (String id : choice.ids()) names.add(line(texts.getOrDefault(id, List.of(Component.text(id))), " "));
        boolean known = choice.chosen() >= 0 && choice.chosen() < names.size();
        Component name = group.isEmpty() ? null : line(group, " ");
        Component label = !known ? name == null ? line(names, " / ") : name
                : name == null ? names.get(choice.chosen()) : line(List.of(name, names.get(choice.chosen())), ": ");
        List<Component> explanations = choice.ids().stream().map(hovers::get).filter(Objects::nonNull).distinct().toList();
        Component details = explanations.isEmpty() ? null : line(explanations, "\n");
        if (known && names.size() == 2) return new Button(label, details, actions.get(choice.ids().get(1 - choice.chosen())), null, name, List.of());
        List<Button> options = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            Component option = i != choice.chosen() ? names.get(i)
                    : names.get(i).append(Component.text(german ? " (ausgewählt)" : " (selected)"));
            options.add(new Button(option, null, actions.get(choice.ids().get(i)), null));
        }
        return new Button(label, details, null, null, name, options);
    }

    /** A prompt with all of its text and choices. Choices without action or tooltip become part of the text. */
    static RheaForm prompt(Component window, Component closeLabel, Component title, List<Component> text,
                           List<Button> choices, Consumer<Player> back, boolean german) {
        List<Component> body = new ArrayList<>();
        if (!plain(title).equals(plain(window))) body.add(clean(title).decorationIfAbsent(TextDecoration.BOLD, TextDecoration.State.TRUE));
        List<Button> buttons = new ArrayList<>();
        List<Button> links = new ArrayList<>();
        for (Component part : text) {
            Component clean = clean(part);
            links(clean, links);
            body.add(clean);
        }
        for (Button choice : choices) {
            Component label = clean(choice.label());
            if (choice.action() == null && choice.details() == null) body.add(label.colorIfAbsent(NamedTextColor.GRAY));
            else buttons.add(new Button(label, choice.details(), choice.action(), null));
        }
        buttons.addAll(links);
        return finish(window, closeLabel, body, buttons, back, german);
    }

    private static RheaForm finish(Component title, Component closeLabel, List<Component> body, List<Button> buttons,
                                   Consumer<Player> back, boolean german) {
        List<Button> all = new ArrayList<>(buttons);
        // A button that does something cannot show its hover text as well, so all of them share one page.
        List<Component> explained = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Button button : buttons) {
            if (button.action() == null || button.details() == null || !seen.add(plain(button.details()))) continue;
            explained.add(button.heading().decorate(TextDecoration.BOLD).append(Component.newline())
                    .append(Component.empty().decoration(TextDecoration.BOLD, false).append(clean(button.details()))));
        }
        if (!explained.isEmpty())
            all.add(new Button(Component.text(german ? "Erklärungen" : "Explanations"), line(explained, "\n\n"), null, null));
        if (back != null) all.add(new Button(Component.text(german ? "Zurück" : "Back"), null, back, null));
        return new RheaForm(title, closeLabel, body, all);
    }

    /** The page behind a button that explains something or lists options. */
    RheaForm details(Button button, boolean german, Consumer<Player> back) {
        List<Button> all = new ArrayList<>(button.options());
        all.add(new Button(Component.text(german ? "Zurück" : "Back"), null, back, null));
        return new RheaForm(button.heading(), closeLabel, button.details() == null ? List.of() : List.of(clean(button.details())), all);
    }

    /** Buttons of Java Edition have a single line. */
    static Component singleLine(Component label) {
        return label.replaceText(config -> config.matchLiteral("\n").replacement(" · "));
    }

    Component text() {
        return line(body, "\n");
    }

    private static Component label(RheaTemplate.Item item, List<Component> texts, Component details, List<Component> group,
                                   List<Component> body, boolean german) {
        List<Component> readable = texts.stream().filter(RheaForm::readable).toList();
        if (readable.isEmpty()) {
            // Buttons with only an icon explain themselves on hover, and that starts with their name.
            return item.text() == null && texts.isEmpty() && details != null ? firstLine(details) : name(item, texts, german);
        }
        Component label = readable.getFirst();
        List<Component> second = new ArrayList<>();
        int length = 0;
        boolean fits = true;
        for (Component part : readable.subList(1, readable.size())) {
            length += plain(part).length() + 3;
            if (length > SECOND_LINE || plain(part).contains("\n")) {
                fits = false;
                break;
            }
            second.add(part);
        }
        if (!fits) {
            // Read it above, press the button with the same name below.
            body.add(line(List.of(label.decorate(TextDecoration.BOLD), line(readable.subList(1, readable.size()), "\n")), "\n"));
        }
        if (!group.isEmpty()) label = line(List.of(line(group, " "), label), ": ");
        return second.isEmpty() ? label : line(List.of(label, line(second, " · ")), "\n");
    }

    /** Names a button that shows only a picture or an arrow. */
    private static Component name(RheaTemplate.Item item, List<Component> texts, boolean german) {
        if (item.text() != null) return Component.text(item.text());
        String id = item.id().toLowerCase(Locale.ROOT);
        if (id.matches("(.*[:_])?prev(ious)?")) return Component.text(german ? "Vorherige Seite" : "Previous page");
        if (id.matches("(.*[:_])?next")) return Component.text(german ? "Nächste Seite" : "Next page");
        if (!texts.isEmpty()) return line(texts, " ");
        String words = id.replaceAll("[:_-]+", " ").trim();
        return Component.text(words.isEmpty() ? "?" : Character.toUpperCase(words.charAt(0)) + words.substring(1));
    }

    private static Component meter(Rhea.Meter meter) {
        int filled = (int) Math.round(meter.fraction() * 10);
        return Component.text("█".repeat(filled), meter.color())
                .append(Component.text("█".repeat(10 - filled), NamedTextColor.DARK_GRAY))
                .append(Component.text(" " + Math.round(meter.fraction() * 100) + " %", NamedTextColor.WHITE));
    }

    private static List<Component> chart(Rhea.BarSeries chart) {
        double maximum = Math.max(1, Stream.concat(chart.first().stream(), chart.second().stream())
                .mapToDouble(Double::doubleValue).max().orElse(0));
        List<Component> rows = new ArrayList<>();
        if (!chart.first().isEmpty()) rows.add(row(chart.first(), maximum, chart.firstColor()));
        if (!chart.second().isEmpty()) rows.add(row(chart.second(), maximum, chart.secondColor()));
        return rows;
    }

    private static Component row(List<Double> values, double maximum, TextColor color) {
        StringBuilder bars = new StringBuilder();
        for (double value : values) bars.append(BARS.charAt(value <= 0 ? 1 : (int) Math.max(1, Math.round(value / maximum * 8))));
        return Component.text(bars.toString(), color);
    }

    private static String action(RheaTemplate template, RheaTemplate.Item item) {
        if (item.action() != null || !item.type().equals("slot")) return item.action();
        return template.slot(item.id()).action();
    }

    /** Text of a label or filled slot, or null. */
    private static Component text(RheaTemplate.Item item, Map<String, Component> slots) {
        Component text = switch (item.type()) {
            case "slot" -> slots.get(item.id()) == null ? null : clean(slots.get(item.id()));
            case "label" -> Component.text(item.text());
            default -> null;
        };
        return text == null || plain(text).isBlank() ? null : text;
    }

    /** Collects links, which a form can only offer as buttons. The words of a wrapped link come as separate pieces. */
    private static void links(Component text, List<Button> links) {
        List<Map.Entry<ClickEvent, StringBuilder>> runs = new ArrayList<>();
        links(text, null, runs);
        for (int i = 0; i < runs.size(); i++) {
            ClickEvent click = runs.get(i).getKey();
            if (click == null) continue;
            StringBuilder label = new StringBuilder(runs.get(i).getValue());
            while (i + 2 < runs.size() && click.equals(runs.get(i + 2).getKey()) && runs.get(i + 1).getValue().toString().isBlank()) {
                label.append(' ').append(runs.get(i + 2).getValue());
                i += 2;
            }
            String name = label.toString().strip();
            if (!name.isEmpty() && links.stream().noneMatch(link -> click.equals(link.link())))
                links.add(new Button(Component.text(name), null, null, click));
        }
    }

    private static void links(Component part, ClickEvent inherited, List<Map.Entry<ClickEvent, StringBuilder>> runs) {
        ClickEvent click = part.clickEvent() != null ? part.clickEvent() : inherited;
        String content = part instanceof TextComponent text ? text.content() : "";
        if (!content.isEmpty()) {
            if (runs.isEmpty() || !Objects.equals(runs.getLast().getKey(), click))
                runs.add(new AbstractMap.SimpleEntry<>(click, new StringBuilder()));
            runs.getLast().getValue().append(content);
        }
        for (Component child : part.children()) links(child, click, runs);
    }

    private static Component clean(Component value) {
        List<Component> children = value.children().stream().map(RheaForm::clean).toList();
        if (value instanceof TextComponent text) value = text.content(ICONS.matcher(text.content()).replaceAll(""));
        return value.font(null).children(children);
    }

    private static Component line(List<Component> parts, String separator) {
        Component line = Component.empty();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) line = line.append(Component.text(separator));
            line = line.append(parts.get(i));
        }
        return line;
    }

    private static Component firstLine(Component label) {
        String text = plain(label);
        int end = text.indexOf('\n');
        return Component.text(end < 0 ? text : text.substring(0, end));
    }

    private static boolean readable(Component text) {
        return READABLE.matcher(plain(text)).find();
    }

    private static String plain(Component text) {
        return PlainTextComponentSerializer.plainText().serialize(text);
    }
}
