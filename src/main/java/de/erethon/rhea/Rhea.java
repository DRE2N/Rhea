package de.erethon.rhea;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/** Shows compiled Rhea pages as Paper dialogs. Keep one instance per plugin. */
public final class Rhea {
    static final char MINUS_ONE = '\uF000';
    private static final char MINUS_HALF = '\uF014';
    private static final char PLUS_HALF = '\uF015';
    private static final char MINUS_QUARTER = '\uF016';
    private static final char PLUS_QUARTER = '\uF017';
    private static final int WIDTH_GUARD = 8;
    private static final int[] NEGATIVE_WIDTHS = {512, 256, 128, 64, 32, 16, 8, 4, 2, 1};
    private static final char[] NEGATIVE_GLYPHS = {'\uF001', '\uF002', '\uF003', '\uF004', '\uF005',
            '\uF006', '\uF007', '\uF008', '\uF009', '\uF000'};
    /** Authored action that leads back. */
    static final String BACK = "back";
    private static final int[] POSITIVE_WIDTHS = {512, 256, 128, 64, 32, 16, 8, 4, 2, 1};
    private static final char[] POSITIVE_GLYPHS = {'\uF013', '\uF012', '\uF011', '\uF010', '\uF00F',
            '\uF00E', '\uF00D', '\uF00C', '\uF00B', '\uF00A'};

    /** Names the close button of a page without a player. */
    static final String CLOSE = "close";

    private final JavaPlugin plugin;
    private final RheaText text;
    private final Map<String, RheaText> slotFonts = new ConcurrentHashMap<>();
    private final RheaLive updates;
    private final RheaClicks clicks;
    private boolean listening;

    /** Uses the plugin scheduler for click callbacks and the close button.
     * @param plugin owning plugin
     */
    public Rhea(JavaPlugin plugin) { this(plugin, null); }

    /** Uses a bundled body font to measure and wrap live text automatically.
     * @param plugin owning plugin
     * @param text body font matching the compiled template
     */
    public Rhea(JavaPlugin plugin, RheaText text) {
        this.plugin = Objects.requireNonNull(plugin);
        this.text = text;
        updates = new RheaLive(plugin);
        clicks = new RheaClicks(callback -> ClickEvent.callback(callback, ClickCallback.Options.builder()
                .uses(ClickCallback.UNLIMITED_USES).lifetime(ClickCallback.DEFAULT_LIFETIME).build()), System::currentTimeMillis);
    }

    /**
     * One live-text line for the lower-level {@code show} method. {@code width}
     * is its client-font advance in pixels, measured to a quarter pixel.
     * @param content text to render
     * @param width measured advance in pixels
     * @param wrapped whether the line continues the one before it
     */
    public record SlotLine(Component content, double width, boolean wrapped) {
        /** A line that starts a new paragraph.
         * @param content text to render
         * @param width measured advance in pixels
         */
        public SlotLine(Component content, double width) { this(content, width, false); }

        /** Checks the measured width.
         * @param content text to render
         * @param width measured advance in pixels
         * @param wrapped whether the line continues the one before it
         */
        public SlotLine {
            Objects.requireNonNull(content);
            if (!Double.isFinite(width) || width < 0 || width * 4 != Math.rint(width * 4))
                throw new IllegalArgumentException("Slot line width must be a nonnegative multiple of a quarter pixel");
        }
    }

    /** One colored part of a meter, between zero and one. Later parts cover earlier ones. */
    public record Span(double from, double to, TextColor color) {
        public Span {
            if (!Double.isFinite(from) || !Double.isFinite(to)) throw new IllegalArgumentException("Meter parts must be finite");
            Objects.requireNonNull(color);
            from = Math.clamp(from, 0, 1);
            to = Math.clamp(to, from, 1);
        }
    }

    /** A filled share between zero and one, tinted with a readable color.
     * @param fraction filled share
     * @param color color of the filled share
     * @param parts drawn instead of the single fill if there are any
     */
    public record Meter(double fraction, TextColor color, List<Span> parts) {
        public Meter {
            if (!Double.isFinite(fraction)) throw new IllegalArgumentException("Meter fraction must be finite");
            Objects.requireNonNull(color);
            fraction = Math.max(0, Math.min(1, fraction));
            parts = List.copyOf(parts);
        }

        public Meter(double fraction, TextColor color) { this(fraction, color, List.of()); }

        List<Span> spans() { return parts.isEmpty() ? List.of(new Span(0, fraction, color)) : parts; }
    }

    /** How an area of a map looks.
     * @param color tint of the whole area
     * @param stripes color of stripes on top, or null
     * @param outline color of a line along its border, or null
     * @param marker icon in its middle, or null
     * @param markerColor tint of the marker
     */
    public record Area(TextColor color, TextColor stripes, TextColor outline, String marker, TextColor markerColor) {
        private static final TextColor PLATE = TextColor.color(0x12181B);

        public Area {
            Objects.requireNonNull(color);
            if (marker != null) Objects.requireNonNull(markerColor);
        }

        public static Area of(TextColor color) { return new Area(color, null, null, null, null); }

        public Area striped(TextColor stripes) { return new Area(color, Objects.requireNonNull(stripes), outline, marker, markerColor); }

        public Area outlined(TextColor outline) { return new Area(color, stripes, Objects.requireNonNull(outline), marker, markerColor); }

        /** Puts an icon from the icons folder in the middle. An icon called {@code marker} is painted dark behind it. */
        public Area marked(String icon, TextColor tint) { return new Area(color, stripes, outline, Objects.requireNonNull(icon), tint); }
    }

    private record IconGlyph(String name, TextColor color) { }

    /** What the painted page shows beyond text: shapes, icons and hover cards. */
    private record Decor(Map<String, Meter> meters, Map<String, BarSeries> charts, Map<String, IconGlyph> icons,
                         Map<String, RheaTip> tips, Map<String, List<RheaTip>> chartTips, Map<String, Area> areas) {
        static final Decor NONE = new Decor(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    }

    /** Two series of up to fourteen nonnegative values. */
    public record BarSeries(List<Double> first, List<Double> second, TextColor firstColor, TextColor secondColor) {
        public BarSeries {
            first = List.copyOf(first);
            second = List.copyOf(second);
            Objects.requireNonNull(firstColor);
            Objects.requireNonNull(secondColor);
            if (first.size() > 14 || second.size() > 14 || first.stream().anyMatch(v -> !Double.isFinite(v) || v < 0)
                    || second.stream().anyMatch(v -> !Double.isFinite(v) || v < 0))
                throw new IllegalArgumentException("Bar series needs at most 14 finite nonnegative values");
        }
    }

    private record Form(List<DialogInput> inputs, Component submit, BiConsumer<Player, DialogResponseView> onSubmit) {
        static final Form NONE = new Form(List.of(), null, null);
    }

    /** Starts a dialog with fluent bindings for live text and actions. */
    public DialogBuilder dialog(RheaTemplate template, Component title, Component closeLabel) {
        return new DialogBuilder(template, title, closeLabel);
    }

    /**
     * Whether a player gets painted pages. Bedrock players and players without the resource pack get native forms.
     * Useful for anything else that is drawn with the resource pack.
     */
    public static boolean isPainted(Player player) {
        return !RheaForm.wantedBy(player);
    }

    /**
     * Leads back to the window the player came from, or closes the current one if it was opened directly.
     * Pages with an authored {@code back} action do this on their own.
     */
    public void back(Player player) {
        Consumer<Player> previous = RheaTrail.of(plugin, player).back(System.currentTimeMillis());
        if (previous == null) {
            player.closeDialog();
            clicks.close(player.getUniqueId());
        } else previous.accept(player);
    }

    /**
     * Creates a click event for a link inside live text. The page it opens leads back like one opened by an action.
     * It works once, and the action stays in memory for twelve hours, so it should not hold on to much.
     * @param player the only player whose clicks count
     * @param action runs on the main thread
     */
    public ClickEvent click(Player player, Consumer<Player> action) {
        UUID id = player.getUniqueId();
        return ClickEvent.callback(audience -> {
            if (audience instanceof Player clicked && clicked.getUniqueId().equals(id)) run(clicked, action);
        });
    }

    /** Stands for an action on a page without a player, where a click can only send an event. */
    private record FixedClick(ClickEvent event) implements Consumer<Player> {
        @Override
        public void accept(Player player) {
            throw new UnsupportedOperationException("The client sends an event instead");
        }
    }

    private ClickEvent event(RheaClicks.Page links, Consumer<Player> action) {
        return action instanceof FixedClick fixed ? fixed.event() : links.click(clicked -> run(clicked, action));
    }

    private void run(Player clicked, Consumer<Player> action) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            RheaTrail.of(plugin, clicked).click(System.currentTimeMillis());
            action.accept(clicked);
        });
    }

    /**
     * Says that a click in an inventory menu is about to open another window, so that window leads back to the menu.
     * Clicks on Rhea pages do this on their own.
     */
    public void clicked(Player player) {
        RheaTrail.of(plugin, player).click(System.currentTimeMillis());
    }

    /**
     * Puts a window that is not a Rhea page, such as an inventory menu, on the player's trail.
     * Call it when the window opens, and {@link #back} from its back button.
     * @param route name of the window; opening the same route again does not add another step
     * @param reopen opens the window again
     */
    public void enter(Player player, String route, Consumer<Player> reopen) {
        RheaTrail.of(plugin, player).enter(plugin.getName() + ":" + route, reopen, System.currentTimeMillis());
    }

    /**
     * Continues from a click on a {@link DialogBuilder#standalone} page: it becomes the first window of the player's trail,
     * and the next one leads back to it.
     * @param route name of the window, the same as in {@link DialogBuilder#route}
     * @param reopen opens the window again, now for this player
     */
    public void follow(Player player, String route, Consumer<Player> reopen) {
        RheaTrail trail = RheaTrail.of(plugin, player);
        trail.clear();
        trail.enter(plugin.getName() + ":" + route, reopen, System.currentTimeMillis());
        trail.click(System.currentTimeMillis());
    }

    /** Returns the slot's compiled font for measuring or paginating text. */
    public RheaText text(RheaTemplate template, String slotId) {
        return fontFor(template, template.slot(slotId));
    }

    /** Bind the dynamic parts of one dialog before showing it. */
    public final class DialogBuilder {
        private final RheaTemplate template;
        private final Component title;
        private final Component closeLabel;
        private final Map<String, Component> textSlots = new HashMap<>();
        private final Map<String, List<SlotLine>> lineSlots = new HashMap<>();
        private final Map<String, Consumer<Player>> actions = new HashMap<>();
        private final Map<String, Component> hovers = new HashMap<>();
        private final List<RheaForm.Choice> choices = new ArrayList<>();
        private final Map<String, Meter> meters = new HashMap<>();
        private final Map<String, BarSeries> charts = new HashMap<>();
        private final Map<String, IconGlyph> icons = new HashMap<>();
        private final Map<String, RheaTip> tips = new HashMap<>();
        private final Map<String, List<RheaTip>> chartTips = new HashMap<>();
        private final Map<String, Area> areas = new HashMap<>();
        private List<DialogInput> inputs = List.of();
        private Component submitLabel;
        private BiConsumer<Player, DialogResponseView> onSubmit;
        private String route;
        private Consumer<Player> reopen = this::show;
        private boolean live;

        private DialogBuilder(RheaTemplate template, Component title, Component closeLabel) {
            this.template = Objects.requireNonNull(template);
            this.title = Objects.requireNonNull(title);
            this.closeLabel = Objects.requireNonNull(closeLabel);
            route = template.id();
        }

        /**
         * Sets how the page appears on the way back. Pages that share a route, such as the tabs of a window, are
         * one step. By default every template is a step of its own and reopens with the same content.
         * @param id name of the step, unique within the plugin
         * @param reopen opens the page again with current data
         */
        public DialogBuilder route(String id, Consumer<Player> reopen) {
            route = Objects.requireNonNull(id);
            this.reopen = Objects.requireNonNull(reopen);
            return this;
        }

        /**
         * Keeps the page up to date while it is open: it is built again every second with what {@link #route} opens,
         * and sent if anything on it changed. Pages with inputs and native forms stay as they are,
         * as a new one would discard what the player typed.
         */
        public DialogBuilder live() {
            live = true;
            return this;
        }

        /** Fills a live slot, measuring and wrapping with its CSS font. */
        public DialogBuilder slot(String id, Component value) {
            template.slot(id);
            textSlots.put(id, Objects.requireNonNull(value));
            return this;
        }

        /** Supplies premeasured lines, useful for pagination. */
        public DialogBuilder lines(String id, List<SlotLine> value) {
            template.slot(id);
            lineSlots.put(id, List.copyOf(value));
            return this;
        }

        /** Binds a click callback to an authored action ID. */
        public DialogBuilder action(String id, Consumer<Player> callback) {
            if (!template.actions().contains(id)) throw new IllegalArgumentException("Unknown Rhea action: " + id);
            actions.put(id, Objects.requireNonNull(callback));
            return this;
        }

        /**
         * Marks bound actions as the options of one setting. Bedrock players get a single button for them, which
         * switches between two options or lists all of them.
         * @param ids action IDs of the options in order
         * @param chosen index of the current option, or -1
         */
        public DialogBuilder choice(List<String> ids, int chosen) {
            for (String id : ids) if (!template.actions().contains(id)) throw new IllegalArgumentException("Unknown Rhea action: " + id);
            choices.add(new RheaForm.Choice(ids, chosen));
            return this;
        }

        /** Adds hover text to an authored action ID. */
        public DialogBuilder hover(String id, Component value) {
            if (!template.actions().contains(id)) throw new IllegalArgumentException("Unknown Rhea action: " + id);
            hovers.put(id, Objects.requireNonNull(value));
            return this;
        }

        /** Shows a painted card while the mouse is on an authored action ID. */
        public DialogBuilder hover(String id, RheaTip card) {
            hover(id, card.plain());
            tips.put(id, card);
            return this;
        }

        /** Draws an icon from the icons folder, tinted with a color. White keeps its own colors. */
        public DialogBuilder icon(String id, String name, TextColor color) {
            template.icon(id);
            template.glyph(name);
            icons.put(id, new IconGlyph(name, Objects.requireNonNull(color)));
            return this;
        }

        /**
         * Paints an area of a map. Click and hover are bound to the same ID.
         * @param id map and area, such as {@code war:12}
         */
        public DialogBuilder area(String id, Area look) {
            template.area(id);
            if (look.marker() != null) template.glyph(look.marker());
            areas.put(id, look);
            return this;
        }

        /** Fills a horizontal meter with several colored parts, such as shares of a whole or a mark. */
        public DialogBuilder meter(String id, List<Span> parts) {
            if (!"horizontal".equals(template.visual(id).kind())) throw new IllegalArgumentException("Expected a horizontal meter: " + id);
            if (parts.isEmpty()) return this;
            meters.put(id, new Meter(parts.stream().mapToDouble(Span::to).max().orElse(0), parts.getFirst().color(), parts));
            return this;
        }

        /** Shows a card for each pair of bars, in the order of the values. */
        public DialogBuilder barHovers(String id, List<RheaTip> cards) {
            RheaTemplate.Visual visual = template.visual(id);
            if (!"bars".equals(visual.kind()) || cards.size() > visual.points())
                throw new IllegalArgumentException("Expected at most one card for each pair of bars: " + id);
            chartTips.put(id, List.copyOf(cards));
            return this;
        }

        /** Fills a horizontal or vertical authored meter. */
        public DialogBuilder meter(String id, double fraction, TextColor color) {
            if ("bars".equals(template.visual(id).kind())) throw new IllegalArgumentException("Expected a meter: " + id);
            meters.put(id, new Meter(fraction, color));
            return this;
        }

        /** Draws paired bars, scaling both series to their largest value. */
        public DialogBuilder bars(String id, List<Double> first, List<Double> second,
                                  TextColor firstColor, TextColor secondColor) {
            if (!"bars".equals(template.visual(id).kind())) throw new IllegalArgumentException("Expected bars: " + id);
            charts.put(id, new BarSeries(first, second, firstColor, secondColor));
            return this;
        }

        /** Puts native input fields below the page. Add {@link #submit} to read them. */
        public DialogBuilder inputs(List<DialogInput> value) {
            inputs = List.copyOf(value);
            return this;
        }

        /** Adds a native submit button beside the close button. The dialog closes before the callback runs. */
        public DialogBuilder submit(Component label, BiConsumer<Player, DialogResponseView> callback) {
            submitLabel = Objects.requireNonNull(label);
            onSubmit = Objects.requireNonNull(callback);
            return this;
        }

        /** Opens the completed dialog for a player. */
        public void show(Player player) {
            if (RheaForm.wantedBy(player)) {
                Map<String, Component> texts = RheaForm.join(lineSlots);
                texts.putAll(textSlots);
                // A live page turns into a form if the resource pack is lost while it is open.
                if (updates.isUpdating(player)) RheaTrail.of(plugin, player).update(reopen);
                else Rhea.this.enter(player, route, reopen);
                Rhea.this.showForm(player, template, title, closeLabel, texts, actions, hovers, choices, meters, charts,
                        new Form(inputs, submitLabel, onSubmit));
                return;
            }
            boolean follows = live && inputs.isEmpty() && onSubmit == null;
            Object content = follows ? content() : null;
            boolean updating = updates.isUpdating(player);
            // Most updates change nothing, so look before measuring and wrapping the text
            if (updating && updates.isUnchanged(player, content)) return;
            Map<String, List<SlotLine>> fitted = new HashMap<>(lineSlots);
            for (var entry : textSlots.entrySet()) {
                RheaTemplate.Slot slot = template.slot(entry.getKey());
                List<SlotLine> lines;
                try {
                    lines = fontFor(template, slot).fit(entry.getValue(), slot);
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException("Cannot fit Rhea slot " + template.id() + "/" + slot.id(), ex);
                }
                if (fitted.putIfAbsent(entry.getKey(), lines) != null)
                    throw new IllegalArgumentException("Slot " + slot.id() + " has both text and lines");
            }
            if (updating) RheaTrail.of(plugin, player).update(reopen);
            else Rhea.this.enter(player, route, reopen);
            Rhea.this.show(player, template, title, closeLabel, fitted, actions, hovers,
                    new Decor(meters, charts, icons, tips, chartTips, areas), new Form(inputs, submitLabel, onSubmit));
            if (follows) updates.follow(player, content, reopen);
        }

        /**
         * Builds the page without a player, for example for the dialog registry, which the client gets before it joins.
         * Such a page knows nothing about who looks at it, so clicks only send an event, and live text is the same for everyone.
         * Listen for the event, call {@link Rhea#follow} and do what the action stands for.
         * @param painted whether to use the artwork, or the native form for players who cannot see it
         * @param clicks the event of every action ID of the page and of {@code close}, usually {@link ClickEvent#custom}. Null leaves an action out.
         */
        public Dialog standalone(boolean painted, Function<String, ClickEvent> clicks) {
            if (!inputs.isEmpty() || onSubmit != null) throw new IllegalStateException("Inputs need a player");
            Map<String, Consumer<Player>> fixed = new HashMap<>();
            for (String id : template.actions()) if (clicks.apply(id) instanceof ClickEvent event) fixed.put(id, new FixedClick(event));
            FixedClick close = new FixedClick(Objects.requireNonNull(clicks.apply(CLOSE), "The close button needs an event"));
            if (!painted) {
                Map<String, Component> texts = RheaForm.join(lineSlots);
                texts.putAll(textSlots);
                return form(null, close, RheaForm.of(template, title, closeLabel, texts, fixed, Map.of(), List.of(), meters, charts, false), Form.NONE, false);
            }
            Map<String, List<SlotLine>> lines = new HashMap<>(lineSlots);
            textSlots.forEach((id, text) -> lines.put(id, fontFor(template, template.slot(id)).fit(text, template.slot(id))));
            return paint(null, close, template, title, closeLabel, lines, fixed, hovers, new Decor(meters, charts, icons, tips, chartTips, areas), Form.NONE);
        }

        /** Everything that can be seen on the page. */
        private Object content() {
            return List.of(template.id(), title, Map.copyOf(textSlots), Map.copyOf(lineSlots), Set.copyOf(actions.keySet()), Map.copyOf(hovers),
                    Map.copyOf(meters), Map.copyOf(charts), Map.copyOf(icons), Map.copyOf(areas), cards(tips, RheaTip::content),
                    cards(chartTips, cards -> cards.stream().map(RheaTip::content).toList()));
        }

        private static <T> Map<String, Object> cards(Map<String, T> cards, Function<T, Object> content) {
            Map<String, Object> result = new HashMap<>();
            cards.forEach((id, card) -> result.put(id, content.apply(card)));
            return result;
        }
    }

    /** Fits live components into their authored slots before opening the dialog.
     * Overflow is shortened with an ellipsis. For pagination, use {@link RheaText#wrap(Component, int)}
     * and the line-based {@link #show(Player, RheaTemplate, Component, Component, Map, Map)}.
     * @param player viewer
     * @param template compiled page
     * @param title native dialog title
     * @param closeLabel native close button label
     * @param slots live text by slot ID
     * @param actions click handlers by action ID
     */
    public void showText(Player player, RheaTemplate template, Component title, Component closeLabel,
                         Map<String, Component> slots, Map<String, Consumer<Player>> actions) {
        showText(player, template, title, closeLabel, slots, actions, Map.of());
    }

    /** Fits live components into slots, with optional action hover text.
     * @param player viewer
     * @param template compiled page
     * @param title native dialog title
     * @param closeLabel native close button label
     * @param slots live text by slot ID
     * @param actions click handlers by action ID
     * @param hovers hover text by action ID
     */
    public void showText(Player player, RheaTemplate template, Component title, Component closeLabel,
                         Map<String, Component> slots, Map<String, Consumer<Player>> actions,
                         Map<String, Component> hovers) {
        if (RheaForm.wantedBy(player)) {
            showForm(player, template, title, closeLabel, slots, actions, hovers, List.of(), Map.of(), Map.of(), Form.NONE);
            return;
        }
        Map<String, List<SlotLine>> lines = new HashMap<>();
        for (var entry : slots.entrySet()) {
            RheaTemplate.Slot slot = template.slot(entry.getKey());
            lines.put(entry.getKey(), fontFor(template, slot).fit(entry.getValue(), slot));
        }
        show(player, template, title, closeLabel, lines, actions, hovers);
    }

    /**
     * Loads everything a page needs, which otherwise happens while it opens for the first time. Can be called off the main thread.
     * @param template compiled page
     */
    public void prepare(RheaTemplate template) {
        template.slots().stream().filter(slot -> slot.fontFile() != null).map(slot -> fontFor(template, slot)).distinct().forEach(RheaText::prepare);
        paint(null, null, template, Component.empty(), Component.empty(), Map.of(), Map.of(), Map.of(), Decor.NONE, Form.NONE);
    }

    private RheaText fontFor(RheaTemplate template, RheaTemplate.Slot slot) {
        if (slot.fontFile() == null) {
            if (text == null) throw new IllegalStateException("This template needs a RheaText or compiled slot fonts");
            return text;
        }
        if (template.resourceBase() == null)
            throw new IllegalStateException("Load templates with RheaTemplate.read(plugin, path) for automatic fonts");
        String path = template.resourceBase() + "fonts/" + slot.fontFile();
        return slotFonts.computeIfAbsent(path, ignored ->
                new RheaText(plugin.getResource(path), (float) slot.fontSize(), slot.fontOversample()));
    }

    /** Font of the hover cards, "title" or "body". */
    RheaText tipFont(RheaTemplate template, String kind) {
        String path = template.resourceBase() + "fonts/tip_" + kind + ".ttf";
        return slotFonts.computeIfAbsent(path, ignored ->
                new RheaText(plugin.getResource(path), (float) template.tooltip().size(), template.tooltip().oversample()));
    }

    /** Shows a page with live slots and click handlers. Unbound actions do nothing.
     * @param player viewer
     * @param template compiled page
     * @param title native dialog title
     * @param closeLabel native close button label
     * @param slots live lines by slot ID
     * @param actions click handlers by action ID
     */
    public void show(Player player, RheaTemplate template, Component title, Component closeLabel,
                     Map<String, List<SlotLine>> slots, Map<String, Consumer<Player>> actions) {
        show(player, template, title, closeLabel, slots, actions, Map.of());
    }

    /**
     * Shows a page with click handlers and hover text keyed by authored action ID.
     * Hover text also works when an action has no click handler.
     * @param player viewer
     * @param template compiled page
     * @param title native dialog title
     * @param closeLabel native close button label
     * @param slots live lines by slot ID
     * @param actions click handlers by action ID
     * @param hovers hover text by action ID
     */
    public void show(Player player, RheaTemplate template, Component title, Component closeLabel,
                     Map<String, List<SlotLine>> slots, Map<String, Consumer<Player>> actions,
                     Map<String, Component> hovers) {
        if (RheaForm.wantedBy(player)) {
            showForm(player, template, title, closeLabel, RheaForm.join(slots), actions, hovers, List.of(), Map.of(), Map.of(), Form.NONE);
            return;
        }
        show(player, template, title, closeLabel, slots, actions, hovers, Decor.NONE, Form.NONE);
    }

    private void showForm(Player player, RheaTemplate template, Component title, Component closeLabel,
                          Map<String, Component> slots, Map<String, Consumer<Player>> actions, Map<String, Component> hovers,
                          List<RheaForm.Choice> choices, Map<String, Meter> meters, Map<String, BarSeries> charts, Form form) {
        actions = new HashMap<>(actions);
        if (template.actions().contains(BACK)) actions.putIfAbsent(BACK, this::back);
        sendForm(player, RheaForm.of(template, title, closeLabel, slots, actions, hovers, choices, meters, charts,
                RheaForm.german(player)), form);
    }

    /** Sends a page without artwork. Geyser turns it into a native Bedrock form. */
    void sendForm(Player player, RheaForm page) {
        sendForm(player, page, Form.NONE);
    }

    private void sendForm(Player player, RheaForm page, Form form) {
        boolean bedrock = RheaForm.bedrock(player);
        open(player, links -> form(links, null, page, form, bedrock));
    }

    private Dialog form(RheaClicks.Page links, FixedClick fixedClose, RheaForm page, Form form, boolean bedrock) {
        List<ActionButton> buttons = new ArrayList<>();
        if (form.onSubmit() != null) buttons.add(ActionButton.builder(form.submit()).action(submit(links, form)).build());
        for (RheaForm.Button button : page.buttons()) {
            Consumer<Player> action = button.action() != null ? button.action()
                    : clicked -> sendForm(clicked, page.details(button, RheaForm.german(clicked),
                            back -> sendForm(back, page, form)));
            ClickEvent click = button.link() != null ? button.link()
                    : event(links, action);
            buttons.add(ActionButton.builder(bedrock ? button.label() : RheaForm.singleLine(button.label())).width(300)
                    .action(DialogAction.staticAction(click)).build());
        }
        ActionButton close = closeButton(links, fixedClose, page.closeLabel(), 150);
        DialogType type = buttons.isEmpty() ? DialogType.notice(close) : DialogType.multiAction(buttons, close, 1);
        return Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(page.title())
                        .pause(false)
                        // With NONE, Geyser would show the old form again before the next one arrives.
                        .afterAction(DialogBase.DialogAfterAction.CLOSE)
                        .body(page.body().isEmpty() ? List.of() : List.of(DialogBody.plainMessage(page.text(), 400)))
                        .inputs(form.inputs())
                        .build())
                .type(type));
    }

    /** Shows a dialog whose clicks work as long as it is open. */
    private void open(Player player, Function<RheaClicks.Page, Dialog> dialog) {
        if (!listening) {
            listening = true;
            Bukkit.getPluginManager().registerEvents(new Cleanup(clicks), plugin);
        }
        RheaClicks.Page links = clicks.prepare(player.getUniqueId());
        try {
            player.showDialog(dialog.apply(links));
        } catch (RuntimeException ex) {
            clicks.discard(links);
            throw ex;
        }
        clicks.shown(links);
        if (!player.isOnline()) clicks.quit(player.getUniqueId());
    }

    private record Cleanup(RheaClicks clicks) implements Listener {
        @EventHandler
        private void onQuit(PlayerQuitEvent event) {
            clicks.quit(event.getPlayer().getUniqueId());
        }
    }

    private ActionButton closeButton(RheaClicks.Page links, FixedClick fixed, Component label, int width) {
        ActionButton.Builder button = ActionButton.builder(label).width(width);
        if (fixed != null) return button.action(DialogAction.staticAction(fixed.event())).build();
        if (links == null) return button.build();
        return button.action(DialogAction.staticAction(links.click(clicked -> Bukkit.getScheduler().runTask(plugin, () -> {
            RheaTrail.of(plugin, clicked).clear();
            clicked.closeDialog();
            clicks.close(clicked.getUniqueId());
        })))).build();
    }

    private DialogAction submit(RheaClicks.Page links, Form form) {
        UUID id = links.player();
        AtomicReference<BiConsumer<Player, DialogResponseView>> callback = links.keep(form.onSubmit());
        return DialogAction.customClick((response, audience) -> {
            BiConsumer<Player, DialogResponseView> onSubmit = callback.get();
            if (onSubmit != null && audience instanceof Player clicked && clicked.getUniqueId().equals(id)) {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    clicked.closeDialog();
                    clicks.close(id);
                    RheaTrail.of(plugin, clicked).click(System.currentTimeMillis());
                    onSubmit.accept(clicked, response);
                });
            }
        }, ClickCallback.Options.builder().build());
    }

    private void show(Player player, RheaTemplate template, Component title, Component closeLabel,
                     Map<String, List<SlotLine>> slots, Map<String, Consumer<Player>> actions,
                     Map<String, Component> hovers, Decor decor, Form form) {
        Objects.requireNonNull(player);
        open(player, links -> paint(links, null, template, title, closeLabel, slots, actions, hovers, decor, form));
    }

    /** @param links the clicks of the page, null for a dialog that nobody sees or that only has fixed clicks */
    private Dialog paint(RheaClicks.Page links, FixedClick fixedClose, RheaTemplate template, Component title, Component closeLabel,
                         Map<String, List<SlotLine>> slots, Map<String, Consumer<Player>> actions,
                         Map<String, Component> hovers, Decor decor, Form form) {
        Objects.requireNonNull(template);
        if (fixedClose == null && template.actions().contains(BACK) && !actions.containsKey(BACK)) {
            actions = new HashMap<>(actions);
            actions.put(BACK, this::back);
        }
        Map<String, Consumer<Player>> bound = actions;
        Key uiFont = Key.key(template.font());
        Map<String, HoverEvent<?>> cards = new HashMap<>();
        hovers.forEach((id, hover) -> cards.put(id, decor.tips().containsKey(id)
                ? decor.tips().get(id).event(this, template) : RheaTip.text(this, template, hover)));
        Map<Integer, List<Component>> overlays = new HashMap<>();
        for (RheaTemplate.AreaMap map : template.maps() == null ? List.<RheaTemplate.AreaMap>of() : template.maps())
            areas(overlays, template, map, decor.areas(), (glyphs, action) -> interactive(glyphs, action, links, bound, cards));
        for (var entry : decor.meters().entrySet()) {
            RheaTemplate.Visual visual = template.visual(entry.getKey());
            Meter meter = entry.getValue();
            if ("horizontal".equals(visual.kind())) {
                for (Span span : meter.spans()) {
                    int start = (int) Math.round(visual.width() * span.from());
                    int pixels = (int) Math.round(visual.width() * span.to()) - start;
                    if (pixels <= 0) continue;
                    Component fill = fill(template, visual.font(), pixels, span.color());
                    if (visual.action() != null) fill = interactive(fill, visual.action(), links, actions, cards);
                    place(overlays, template, visual.row(), visual.x() + start, fill, pixels);
                }
            } else if ("vertical".equals(visual.kind())) {
                int pixels = (int) Math.round(visual.height() * meter.fraction());
                for (int row = 0; row < visual.height() / 9; row++) {
                    int filled = Math.clamp(pixels - (visual.height() - (row + 1) * 9), 0, 9);
                    if (filled > 0) addVisual(overlays, template, visual.y() / 9 + row, visual.x(),
                            String.valueOf((char) (0xF80F + filled)), meter.color());
                }
            }
        }
        for (var entry : decor.charts().entrySet()) {
            RheaTemplate.Visual visual = template.visual(entry.getKey());
            BarSeries chart = entry.getValue();
            int pointWidth = visual.width() / visual.points();
            double maximum = Math.max(1, Math.max(chart.first().stream().mapToDouble(Double::doubleValue).max().orElse(0),
                    chart.second().stream().mapToDouble(Double::doubleValue).max().orElse(0)));
            for (int point = 0; point < visual.points(); point++) {
                for (int series = 0; series < 2; series++) {
                    List<Double> values = series == 0 ? chart.first() : chart.second();
                    int pixels = point < values.size() ? (int) Math.round(visual.height() * values.get(point) / maximum) : 0;
                    for (int row = 0; row < visual.height() / 9; row++) {
                        int filled = Math.clamp(pixels - (visual.height() - (row + 1) * 9), 0, 9);
                        if (filled > 0) addVisual(overlays, template, visual.y() / 9 + row,
                                visual.x() + point * pointWidth + series * 4,
                                String.valueOf((char) (0xF81F + filled)),
                                series == 0 ? chart.firstColor() : chart.secondColor());
                    }
                }
            }
        }
        for (var entry : decor.chartTips().entrySet()) {
            RheaTemplate.Visual visual = template.visual(entry.getKey());
            int pointWidth = visual.width() / visual.points();
            for (int point = 0; point < entry.getValue().size(); point++) {
                Component area = Component.text(spaces(pointWidth)).font(uiFont)
                        .hoverEvent(entry.getValue().get(point).event(this, template));
                for (int row = 0; row < visual.height() / 9; row++)
                    place(overlays, template, visual.y() / 9 + row, visual.x() + point * pointWidth, area, pointWidth);
            }
        }
        for (var entry : decor.icons().entrySet()) {
            RheaTemplate.Icon icon = template.icon(entry.getKey());
            Component glyph = Component.text(template.glyph(entry.getValue().name()), entry.getValue().color())
                    .font(Key.key(template.namespace(), icon.font()));
            if (icon.action() != null) glyph = interactive(glyph, icon.action(), links, actions, cards);
            // Bitmap glyphs advance one pixel more than their width.
            place(overlays, template, icon.row(), icon.x(), glyph, icon.width() + 1);
        }
        for (var entry : slots.entrySet()) {
            RheaTemplate.Slot slot = template.slot(entry.getKey());
            int maxLines = slot.height() / slot.lineAdvance();
            if (entry.getValue().size() > maxLines) throw new IllegalArgumentException("Slot " + slot.id() + " exceeds " + maxLines + " lines");
            if (entry.getValue().isEmpty()) continue;
            List<RheaTemplate.Placement> placements = slot.placements(entry.getValue().size());
            for (int i = 0; i < entry.getValue().size(); i++) {
                RheaTemplate.Placement placement = placements.get(i);
                SlotLine slotLine = entry.getValue().get(i);
                if (slotLine.width() > slot.width()) throw new IllegalArgumentException("Slot line exceeds width of " + slot.id());
                Component content = slotLine.content().font(Key.key(template.namespace(), placement.font()));
                if (slot.action() != null) content = interactive(content, slot.action(), links, actions, cards);
                double offset = switch (slot.align() == null ? "left" : slot.align()) {
                    case "center" -> Math.floor((slot.width() - slotLine.width()) * 2) / 4;
                    case "right" -> slot.width() - slotLine.width();
                    default -> 0;
                };
                Component overlay = Component.text(spaces(-template.width()) + spaces(slot.x() + offset), NamedTextColor.WHITE)
                        .font(uiFont).append(content)
                        .append(Component.text(spaces(template.width() - slot.x() - offset - slotLine.width())).font(uiFont));
                overlays.computeIfAbsent(placement.row(), ignored -> new ArrayList<>()).add(overlay);
            }
        }
        // Lists, as every append copies all children before it
        Component step = Component.text(MINUS_ONE).font(uiFont);
        List<Component> body = new ArrayList<>();
        for (int row = 0; row < template.rows().size(); row++) {
            List<Component> line = new ArrayList<>();
            // FocusableTextWidget measures its height by splitting at the widest
            // rendered line, not at the plain-message width. Give one line a
            // symmetric invisible margin so its measured width includes room
            // for transient advances before our negative spacing glyphs.
            if (row == 0) line.add(Component.text(spaces(WIDTH_GUARD)).font(uiFont));
            for (RheaTemplate.Segment segment : template.rows().get(row)) {
                Component piece = Component.text(segment.glyph(), NamedTextColor.WHITE).font(uiFont);
                if (segment.action() != null) piece = interactive(piece, segment.action(), links, actions, cards);
                line.add(piece);
                line.add(step);
            }
            line.addAll(overlays.getOrDefault(row, List.of()));
            if (row == 0) line.add(Component.text(spaces(WIDTH_GUARD)).font(uiFont));
            if (!line.isEmpty()) body.add(Component.empty().children(line));
            if (row + 1 < template.rows().size()) body.add(Component.newline());
        }
        Component bodyComponent = Component.empty().shadowColor(ShadowColor.none()).children(body);
        int buttonWidth = Math.min(120, Math.max(70, template.width() / 4));
        ActionButton close = closeButton(links, fixedClose, closeLabel, buttonWidth);
        DialogType type = form.onSubmit() == null ? DialogType.notice(close)
                : DialogType.confirmation(ActionButton.builder(form.submit()).width(buttonWidth)
                        .action(submit(links, form)).build(), close);
        return Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(title)
                        .pause(false)
                        .afterAction(DialogBase.DialogAfterAction.NONE)
                        // The client reserves eight pixels of internal padding and centers each text line.
                        .body(List.of(DialogBody.plainMessage(bodyComponent, Math.min(1024, template.width() + 24))))
                        .inputs(form.inputs())
                        .build())
                .type(type));
    }

    /** Paints the areas of a map, puts markers on top and covers them with their click areas. */
    static void areas(Map<Integer, List<Component>> overlays, RheaTemplate template, RheaTemplate.AreaMap map,
                      Map<String, Area> looks, BiFunction<Component, String, Component> interactive) {
        Key font = Key.key(template.namespace(), map.font());
        List<RheaTemplate.Area> shown = map.areas().stream().filter(area -> looks.containsKey(map.id() + ":" + area.id())).toList();
        for (RheaTemplate.Area area : shown) {
            Area look = looks.get(map.id() + ":" + area.id());
            for (RheaTemplate.Tile tile : area.tiles()) {
                if (tile.fill() != null) place(overlays, template, tile.row(), tile.x(), Component.text(tile.fill(), look.color()).font(font), tile.width() + 1);
                if (tile.stripe() != null && look.stripes() != null)
                    place(overlays, template, tile.row(), tile.x(), Component.text(tile.stripe(), look.stripes()).font(font), tile.width() + 1);
                if (tile.edge() != null && look.outline() != null)
                    place(overlays, template, tile.row(), tile.x(), Component.text(tile.edge(), look.outline()).font(font), tile.width() + 1);
            }
        }
        for (RheaTemplate.Area area : shown) {
            Area look = looks.get(map.id() + ":" + area.id());
            if (look.marker() == null || area.marker() == null) continue;
            if (template.hasGlyph("marker")) marker(overlays, template, area.plate(), "marker", Area.PLATE);
            marker(overlays, template, area.marker(), look.marker(), look.markerColor());
        }
        for (RheaTemplate.Area area : shown) for (RheaTemplate.Hit hit : area.hits())
            place(overlays, template, map.row(), hit.x(), interactive.apply(Component.text(hit.text())
                    .font(Key.key(template.namespace(), map.hitFont())), map.id() + ":" + area.id()), hit.width());
    }

    private static void marker(Map<Integer, List<Component>> overlays, RheaTemplate template, RheaTemplate.Icon place, String icon, TextColor color) {
        place(overlays, template, place.row(), place.x(), Component.text(template.glyph(icon), color)
                .font(Key.key(template.namespace(), place.font())), place.width() + 1);
    }

    /** A bar of the given width, built from glyphs of 1 to 32 pixels. */
    static Component fill(RheaTemplate template, String font, int pixels, TextColor color) {
        Component result = Component.empty();
        for (int bit = 5; bit >= 0; bit--) {
            for (int size = 1 << bit; pixels >= size; pixels -= size)
                result = result.append(Component.text(String.valueOf((char) (0xF800 + bit)), color).font(Key.key(template.namespace(), font)))
                        .append(Component.text(MINUS_ONE).font(Key.key(template.font())));
        }
        return result;
    }

    private static void place(Map<Integer, List<Component>> overlays, RheaTemplate template, int row, int x,
                              Component content, int advance) {
        Key font = Key.key(template.font());
        overlays.computeIfAbsent(row, ignored -> new ArrayList<>()).add(Component.empty()
                .append(Component.text(spaces(-template.width()) + spaces(x)).font(font)).append(content)
                .append(Component.text(spaces(template.width() - x - advance)).font(font)));
    }

    private static void addVisual(Map<Integer, List<Component>> overlays, RheaTemplate template,
                                  int row, int x, String glyphs, TextColor color) {
        if (glyphs.isEmpty()) return;
        Component fill = Component.text(spaces(-template.width()) + spaces(x)).font(Key.key(template.font()));
        int width = 0;
        for (int i = 0; i < glyphs.length(); i++) {
            char glyph = glyphs.charAt(i);
            width += glyph >= 0xF820 ? 4 : 6;
            fill = fill.append(Component.text(String.valueOf(glyph), color).font(Key.key(template.font())))
                    .append(Component.text(MINUS_ONE).font(Key.key(template.font())));
        }
        fill = fill.append(Component.text(spaces(template.width() - x - width)).font(Key.key(template.font())));
        overlays.computeIfAbsent(row, ignored -> new ArrayList<>()).add(fill);
    }

    private Component interactive(Component component, String action, RheaClicks.Page links,
                                  Map<String, Consumer<Player>> actions, Map<String, HoverEvent<?>> hovers) {
        Consumer<Player> callback = actions.get(action);
        if (callback != null && (links != null || callback instanceof FixedClick)) component = component.clickEvent(event(links, callback));
        HoverEvent<?> hover = hovers.get(action);
        if (hover != null) component = component.hoverEvent(hover);
        return component;
    }

    static String spaces(double pixels) {
        if (!Double.isFinite(pixels) || pixels * 4 != Math.rint(pixels * 4))
            throw new IllegalArgumentException("Spacing must be a multiple of a quarter pixel");
        if (pixels == 0) return "";
        int remaining = (int) Math.floor(Math.abs(pixels));
        int[] widths = pixels < 0 ? NEGATIVE_WIDTHS : POSITIVE_WIDTHS;
        char[] glyphs = pixels < 0 ? NEGATIVE_GLYPHS : POSITIVE_GLYPHS;
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < widths.length; i++) {
            while (remaining >= widths[i]) { result.append(glyphs[i]); remaining -= widths[i]; }
        }
        int quarterRemainder = ((int) Math.rint(Math.abs(pixels) * 4)) % 4;
        if (quarterRemainder >= 2) result.append(pixels < 0 ? MINUS_HALF : PLUS_HALF);
        if ((quarterRemainder & 1) != 0) result.append(pixels < 0 ? MINUS_QUARTER : PLUS_QUARTER);
        return result.toString();
    }
}
