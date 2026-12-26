package de.erethon.rhea;

import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Notices, choices, confirmations and text prompts on painted pages. The plugin authors the pages
 * {@code prompt-message}, {@code prompt-confirm}, {@code prompt-input} and {@code prompt-1} to
 * {@code prompt-6}; the number is how many choices the page paints.
 *
 * <p>Every page has the slots {@code title} and {@code body}. All but the input page also have
 * {@code body_previous}, {@code body_page} and {@code body_next} with the actions {@code body:previous}
 * and {@code body:next} for longer texts. Choice pages add {@code option:0} with the slot
 * {@code option_0} and so on. The confirmation has {@code answer:yes} and {@code answer:no} with the
 * slots {@code yes} and {@code no}.
 */
public final class RheaPrompt {
    /** The most choices one page shows before a "more" button takes the last place. */
    public static final int MAX_CHOICES = 6;

    private final Rhea rhea;
    private final Map<String, RheaTemplate> templates = new HashMap<>();

    /** Reads the prompt pages from the plugin's resources.
     * @param plugin plugin that bundles the templates
     * @param rhea dialog runtime of the same plugin
     * @param folder resource folder of the templates, such as {@code rhea/templates}
     */
    public RheaPrompt(JavaPlugin plugin, Rhea rhea, String folder) {
        this.rhea = Objects.requireNonNull(rhea);
        for (String id : pages()) templates.put(id, RheaTemplate.read(plugin, folder + "/" + id + ".json"));
    }

    /** Returns the page IDs a plugin has to author. */
    public static List<String> pages() {
        List<String> ids = new ArrayList<>(List.of("prompt-message", "prompt-confirm", "prompt-input"));
        for (int i = 1; i <= MAX_CHOICES; i++) ids.add("prompt-" + i);
        return ids;
    }

    /** Text around the page: the native window title, the native close button and the "more choices" button. */
    public record Labels(Component window, Component close, Component more) {
        public Labels {
            Objects.requireNonNull(window);
            Objects.requireNonNull(close);
            Objects.requireNonNull(more);
        }
    }

    /**
     * One choice. Without an action it is shown greyed out. {@code closes} shuts the window before
     * the action runs; leave it off when the action opens another window.
     */
    public record Choice(Component label, Component tooltip, Consumer<Player> action, boolean closes) {
        public Choice {
            Objects.requireNonNull(label);
        }

        private void run(Player player) {
            if (closes) player.closeDialog();
            action.accept(player);
        }
    }

    /** Shows text with any number of choices, or a plain notice when there are none. */
    public void show(Player player, Labels labels, Component title, List<Component> body, List<Choice> choices) {
        show(player, labels, title, body, List.copyOf(choices), null, 0, 0);
    }

    /**
     * Shows text with choices that change while the player looks at other windows.
     * @param reopen opens the window with current data when the player comes back to it
     */
    public void show(Player player, Labels labels, Component title, List<Component> body, List<Choice> choices,
                     Consumer<Player> reopen) {
        show(player, labels, title, body, List.copyOf(choices), Objects.requireNonNull(reopen), 0, 0);
    }

    private void show(Player player, Labels labels, Component title, List<Component> body, List<Choice> choices,
                      Consumer<Player> reopen, int bodyPage, int first) {
        if (RheaForm.wantedBy(player)) {
            form(player, labels, title, body, choices, reopen != null ? reopen
                    : clicked -> show(clicked, labels, title, body, choices, null, 0, 0));
            return;
        }
        int count = shown(choices.size(), first);
        RheaTemplate template = templates.get(count == 0 ? "prompt-message" : "prompt-" + count);
        boolean paged = choices.size() > MAX_CHOICES;
        Rhea.DialogBuilder page = page(template, labels, title, body, bodyPage,
                (clicked, target) -> show(clicked, labels, title, body, choices, reopen, target, first));
        if (reopen != null) page.route(route(title), reopen);
        int own = paged ? count - 1 : count;
        for (int i = 0; i < own; i++) bind(page, "option:" + i, "option_" + i, choices.get(first + i));
        if (paged) {
            int next = first + own >= choices.size() ? 0 : first + own;
            bind(page, "option:" + own, "option_" + own, new Choice(labels.more(), null,
                    clicked -> show(clicked, labels, title, body, choices, reopen, bodyPage, next), false));
        }
        page.show(player);
    }

    /** How many choice buttons a page starting at {@code first} paints, including the "more" button. */
    static int shown(int choices, int first) {
        if (choices <= MAX_CHOICES) return choices;
        return Math.min(MAX_CHOICES - 1, choices - first) + 1;
    }

    /** Shows text with two answers side by side. */
    public void confirm(Player player, Labels labels, Component title, List<Component> body, Choice yes, Choice no) {
        confirm(player, labels, title, body, yes, no, 0);
    }

    private void confirm(Player player, Labels labels, Component title, List<Component> body, Choice yes, Choice no,
                         int bodyPage) {
        if (RheaForm.wantedBy(player)) {
            form(player, labels, title, body, List.of(yes, no), clicked -> confirm(clicked, labels, title, body, yes, no, 0));
            return;
        }
        Rhea.DialogBuilder page = page(templates.get("prompt-confirm"), labels, title, body, bodyPage,
                (clicked, target) -> confirm(clicked, labels, title, body, yes, no, target));
        bind(page, "answer:yes", "yes", yes);
        bind(page, "answer:no", "no", no);
        page.show(player);
    }

    // A form scrolls, so it needs neither pages for the text nor a limit for the choices.
    private void form(Player player, Labels labels, Component title, List<Component> body, List<Choice> choices,
                      Consumer<Player> reopen) {
        rhea.enter(player, route(title), reopen);
        rhea.sendForm(player, RheaForm.prompt(labels.window(), labels.close(), title, body,
                choices.stream().map(choice -> new RheaForm.Button(choice.label(), choice.tooltip(),
                        choice.action() == null ? null : choice::run, null)).toList(),
                rhea::back, RheaForm.german(player)));
    }

    /** Shows text above native input fields. The window closes before {@code onSubmit} runs. */
    public void input(Player player, Labels labels, Component title, List<Component> body, List<DialogInput> inputs,
                      Component submit, BiConsumer<Player, DialogResponseView> onSubmit) {
        RheaTemplate template = templates.get("prompt-input");
        // Turning a page would clear the fields, so the text is cut to one page.
        Rhea.DialogBuilder page = page(template, labels, title, body, 0, null);
        if (RheaForm.wantedBy(player)) page.lines("body", body.stream().map(part -> new Rhea.SlotLine(part, 0)).toList());
        page.inputs(inputs).submit(submit, onSubmit).show(player);
    }

    private Rhea.DialogBuilder page(RheaTemplate template, Labels labels, Component title, List<Component> body,
                                    int bodyPage, BiConsumer<Player, Integer> turn) {
        RheaTemplate.Slot slot = template.slot("body");
        RheaText font = rhea.text(template, "body");
        List<Rhea.SlotLine> lines = new ArrayList<>();
        for (Component part : body) lines.addAll(font.wrap(part, slot.width()));
        List<List<Rhea.SlotLine>> pages = paginate(lines, slot.height() / slot.lineAdvance());
        int current = Math.clamp(bodyPage, 0, pages.size() - 1);
        Rhea.DialogBuilder page = rhea.dialog(template, labels.window(), labels.close())
                .slot("title", title)
                .lines("body", pages.get(current));
        page.route(route(title), page::show);
        if (pages.size() > 1 && turn != null) {
            page.slot("body_page", Component.text((current + 1) + " / " + pages.size()));
            page.slot("body_previous", Component.text("‹")).slot("body_next", Component.text("›"));
            page.action("body:previous", clicked -> turn.accept(clicked, (current + pages.size() - 1) % pages.size()));
            page.action("body:next", clicked -> turn.accept(clicked, (current + 1) % pages.size()));
        }
        return page;
    }

    private static String route(Component title) {
        return "prompt:" + PlainTextComponentSerializer.plainText().serialize(title);
    }

    /** Splits lines into pages and drops blank lines at the top and bottom of each. */
    static List<List<Rhea.SlotLine>> paginate(List<Rhea.SlotLine> lines, int size) {
        List<List<Rhea.SlotLine>> pages = new ArrayList<>();
        int start = 0;
        while (start < lines.size()) {
            while (start < lines.size() && lines.get(start).width() == 0) start++;
            int end = Math.min(lines.size(), start + size);
            int next = end;
            while (end > start && lines.get(end - 1).width() == 0) end--;
            if (end > start) pages.add(List.copyOf(lines.subList(start, end)));
            start = next;
        }
        return pages.isEmpty() ? List.of(List.of()) : pages;
    }

    private static void bind(Rhea.DialogBuilder page, String action, String slot, Choice choice) {
        page.slot(slot, choice.action() == null ? choice.label().colorIfAbsent(NamedTextColor.GRAY) : choice.label());
        if (choice.action() != null) page.action(action, choice::run);
        if (choice.tooltip() != null) page.hover(action, choice.tooltip());
    }
}
