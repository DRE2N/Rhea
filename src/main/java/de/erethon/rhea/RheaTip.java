package de.erethon.rhea;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

/**
 * A painted hover card with a title, an icon, texts, values and meters. The client draws it as an item tooltip,
 * because only those can bring their own background. Plugins without a {@code tooltip} in {@code rhea.json} show
 * the same content as plain text.
 */
public final class RheaTip {
    private static final int MIN_WIDTH = 96;
    private static final int MAX_WIDTH = 190;
    private static final TextColor TRACK = TextColor.color(0x3A474C);

    private sealed interface Row { }
    private record Text(Component value) implements Row { }
    private record Pair(Component label, Component value) implements Row { }
    private record Fill(double fraction, TextColor color) implements Row { }

    private final Component title;
    private final List<Row> rows = new ArrayList<>();
    private String icon;
    private TextColor iconColor;

    private RheaTip(Component title) { this.title = Objects.requireNonNull(title); }

    /** Starts a card with a title. */
    public static RheaTip of(Component title) { return new RheaTip(title); }

    /** Puts an icon from the icons folder in front of the title. */
    public RheaTip icon(String name, TextColor color) {
        icon = Objects.requireNonNull(name);
        iconColor = Objects.requireNonNull(color);
        return this;
    }

    /** Adds text, which wraps if it is too long. */
    public RheaTip text(Component value) {
        rows.add(new Text(Objects.requireNonNull(value)));
        return this;
    }

    /** Adds a label with its value on the right edge. */
    public RheaTip value(Component label, Component value) {
        rows.add(new Pair(Objects.requireNonNull(label), Objects.requireNonNull(value)));
        return this;
    }

    /** Adds a meter as wide as the card. */
    public RheaTip meter(double fraction, TextColor color) {
        if (!Double.isFinite(fraction)) throw new IllegalArgumentException("Meter fraction must be finite");
        rows.add(new Fill(Math.clamp(fraction, 0, 1), Objects.requireNonNull(color)));
        return this;
    }

    /** Everything that can be seen on the card, to compare it with another one. */
    Object content() {
        return Arrays.asList(title, List.copyOf(rows), icon, iconColor);
    }

    /** The card as plain text, for forms and vanilla tooltips. */
    Component plain() {
        Component result = Component.empty().append(title);
        for (Row row : rows) {
            Component line = switch (row) {
                case Text text -> text.value();
                case Pair pair -> pair.label().append(Component.text(": ")).append(pair.value());
                case Fill fill -> null;
            };
            if (line != null) result = result.append(Component.newline()).append(line);
        }
        return result;
    }

    HoverEvent<?> event(Rhea rhea, RheaTemplate template) {
        if (template.tooltip() == null) return HoverEvent.showText(plain());
        return card(template, "card", lines(template, kind -> rhea.tipFont(template, kind)));
    }

    /** Puts ordinary hover text on the painted background. */
    static HoverEvent<?> text(Rhea rhea, RheaTemplate template, Component value) {
        if (template.tooltip() == null) return HoverEvent.showText(value);
        List<Component> lines;
        try {
            lines = rhea.tipFont(template, "body").wrap(value, MAX_WIDTH).stream().map(line -> body(template, line.content())).toList();
        } catch (IllegalArgumentException untranslated) {
            return HoverEvent.showText(value);
        }
        return card(template, "plain", lines);
    }

    /** All lines of the card. The first one is the title. */
    List<Component> lines(RheaTemplate template, Function<String, RheaText> fonts) {
        RheaText titleFont = fonts.apply("title"), bodyFont = fonts.apply("body");
        Rhea.SlotLine name = titleFont.wrap(title, MAX_WIDTH).getFirst();
        double width = Math.max(MIN_WIDTH, name.width() + (icon == null ? 0 : 16));
        for (Row row : rows) {
            if (row instanceof Pair pair) width = Math.max(width, width(bodyFont, pair.label()) + 12 + width(bodyFont, pair.value()));
            if (row instanceof Text text) for (Rhea.SlotLine line : bodyFont.wrap(text.value(), MAX_WIDTH)) width = Math.max(width, line.width());
        }
        int pixels = (int) Math.ceil(width);
        List<Component> lines = new ArrayList<>();
        Component head = icon == null ? Component.empty()
                : Component.text(template.glyph(icon), iconColor).font(Key.key(template.namespace(), "tip_icons_11_m2")).append(space(template, 4));
        lines.add(Component.empty().append(head).append(name.content().font(Key.key(template.namespace(), "tip_title"))));
        for (Row row : rows) switch (row) {
            case Text text -> bodyFont.wrap(text.value(), MAX_WIDTH).forEach(line -> lines.add(body(template, line.content())));
            case Pair pair -> lines.add(body(template, pair.label())
                    .append(space(template, pixels - width(bodyFont, pair.label()) - width(bodyFont, pair.value())))
                    .append(body(template, pair.value())));
            case Fill fill -> lines.add(Rhea.fill(template, "tip_fill_4_p3", pixels, TRACK).append(space(template, -pixels))
                    .append(Rhea.fill(template, "tip_fill_4_p3", (int) Math.round(pixels * fill.fraction()), fill.color())));
        }
        return lines;
    }

    private static double width(RheaText font, Component value) {
        return font.wrap(value, 1000).getFirst().width();
    }

    private static Component space(RheaTemplate template, double pixels) {
        return Component.text(Rhea.spaces(pixels)).font(Key.key(template.font()));
    }

    private static Component body(RheaTemplate template, Component value) {
        return Component.empty().append(value.font(Key.key(template.namespace(), "tip_body")));
    }

    private static HoverEvent<?> card(RheaTemplate template, String style, List<Component> lines) {
        List<Component> clean = lines.stream().map(line -> (Component) Component.empty().color(NamedTextColor.WHITE)
                .decoration(TextDecoration.ITALIC, false).shadowColor(ShadowColor.none()).append(line)).toList();
        ItemStack item = ItemStack.of(Material.PAPER);
        item.setData(DataComponentTypes.TOOLTIP_STYLE, Key.key(template.namespace(), "rhea_" + style));
        item.setData(DataComponentTypes.CUSTOM_NAME, clean.getFirst());
        if (clean.size() > 1) item.setData(DataComponentTypes.LORE, ItemLore.lore(clean.subList(1, clean.size())));
        return item.asHoverEvent();
    }
}
