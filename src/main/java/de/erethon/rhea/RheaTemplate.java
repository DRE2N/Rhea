package de.erethon.rhea;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.bukkit.plugin.java.JavaPlugin;

/** A page descriptor produced by the Rhea compiler.
 * @param id page ID
 * @param namespace resource-pack namespace
 * @param font bitmap font key
 * @param width canvas width in pixels
 * @param height canvas height in pixels
 * @param rows bitmap rows
 * @param slots live-text regions
 * @param actions authored action IDs
 * @param outline texts, buttons and visuals in reading order, or null for pages from an older compiler
 * @param icons places for icons that the plugin picks
 * @param glyphs character of every icon by name
 * @param maps maps with areas of any shape
 * @param tooltip font settings of the painted hover cards, or null for vanilla tooltips
 * @param resourceBase location of generated font files in the plugin JAR
 */
public record RheaTemplate(String id, String namespace, String font, int width, int height,
                           List<List<Segment>> rows, List<Slot> slots, List<String> actions,
                           List<Visual> visuals, List<Item> outline, List<Icon> icons,
                           Map<String, String> glyphs, List<AreaMap> maps, Tooltip tooltip, String resourceBase) {
    private static final Gson GSON = new Gson();

    public RheaTemplate(String id, String namespace, String font, int width, int height,
                        List<List<Segment>> rows, List<Slot> slots, List<String> actions) {
        this(id, namespace, font, width, height, rows, slots, actions, List.of(), null, List.of(), Map.of(), List.of(), null, null);
    }

    /** Runtime-filled shape measured in the authored page. Horizontal meters have a row and font of their own. */
    public record Visual(String id, String kind, int points, int x, int y, int width, int height,
                         int row, String font, String action) { }

    /** A square place for an icon.
     * @param id icon ID
     * @param x left position in pixels
     * @param y top position in pixels
     * @param width size in pixels
     * @param row glyph row that draws it
     * @param font font that puts it at its exact height
     * @param action containing action ID, or null
     */
    public record Icon(String id, int x, int y, int width, int row, String font, String action) { }

    /** A map whose areas are actions with the ID {@code map:area}.
     * @param row glyph row that holds the click areas
     * @param font font with the painted areas
     * @param hitFont font with the click areas
     */
    public record AreaMap(String id, int row, String font, String hitFont, List<Area> areas) { }

    /** One area of a map.
     * @param marker place for an icon in its middle, or null if there are no icons
     * @param plate slightly larger place behind the marker
     * @param tiles painted parts
     * @param hits invisible glyphs that cover the area
     */
    public record Area(String id, Icon marker, Icon plate, List<Tile> tiles, List<Hit> hits) { }

    /** White glyphs for a part of an area. Each is null if there is nothing to paint. */
    public record Tile(int row, int x, int width, String fill, String stripe, String edge) { }

    /** Invisible glyphs that start at {@code x} and end {@code width} pixels further right. */
    public record Hit(int x, int width, String text) { }

    /** Font settings of the painted hover cards. */
    public record Tooltip(double size, int oversample) { }

    /** One entry of the page as plain text and buttons.
     * @param type action, area, slot, label or visual
     * @param id action, area, slot or visual ID, null for labels
     * @param text text of a label, or the name of an action that is only a picture
     * @param action containing action ID, or null
     * @param group number of the containing {@code data-rhea-group}, or null
     * @param nav whether it is part of the navigation
     */
    public record Item(String type, String id, String text, String action, Integer group, boolean nav) { }

    /** The outline, or slots and actions in authored order if the page has none. */
    List<Item> items() {
        if (outline != null) return outline;
        List<Item> items = new ArrayList<>();
        for (String action : actions) items.add(new Item("action", action, null, action, null, false));
        for (Slot slot : slots) items.add(new Item("slot", slot.id, null, slot.action, null, false));
        return items;
    }

    /** One bitmap glyph and its optional action ID.
     * @param glyph bitmap character
     * @param action action ID, or null
     */
    public record Segment(String glyph, String action) { }
    /** A bounded live-text region. {@code align} is left, center, or right.
     * @param id slot ID
     * @param x left position in pixels
     * @param y top position in pixels
     * @param width region width in pixels
     * @param height region height in pixels
     * @param action containing action ID, or null
     * @param align text alignment
     * @param placements glyph row and font of every line, one list per shown line count;
     *                   a single list when the text starts at the top regardless of its length
     * @param font compiled resource-pack font name
     * @param fontFile local font file bundled beside the template
     * @param fontSize CSS font size in pixels
     * @param fontOversample Minecraft font sampling factor
     * @param lineHeight CSS line height in pixels
     */
    public record Slot(String id, int x, int y, int width, int height, String action, String align,
                       List<List<Placement>> placements, String font, String fontFile, double fontSize,
                       int fontOversample, int lineHeight) {
        /** Pixels between live text lines. */
        public int lineAdvance() { return lineHeight > 0 ? lineHeight : 18; }

        /** Where each line goes when this many lines are shown. */
        List<Placement> placements(int lineCount) {
            return placements.size() == 1 ? placements.getFirst() : placements.get(lineCount - 1);
        }
    }

    /** The glyph row a text line is drawn on, and the font variant that moves it to its exact height. */
    public record Placement(int row, String font) { }

    /** Loads a template and remembers where its generated font files sit in the plugin JAR. */
    public static RheaTemplate read(JavaPlugin plugin, String path) {
        if (path == null || !path.endsWith(".json")) throw new IllegalArgumentException("Expected a template JSON path");
        RheaTemplate page = read(plugin.getResource(path));
        return new RheaTemplate(page.id, page.namespace, page.font, page.width, page.height,
                page.rows, page.slots, page.actions, page.visuals, page.outline, page.icons, page.glyphs, page.maps, page.tooltip, path.substring(0, path.lastIndexOf('/') + 1));
    }

    /** Reads a descriptor bundled in the plugin JAR.
     * @param stream descriptor input
     * @return compiled page
     */
    public static RheaTemplate read(InputStream stream) {
        if (stream == null) throw new IllegalArgumentException("Missing Rhea template");
        try (InputStreamReader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            RheaTemplate template = GSON.fromJson(reader, RheaTemplate.class);
            if (template == null || template.id == null || template.namespace == null || template.font == null ||
                    template.rows == null || template.slots == null || template.actions == null ||
                    template.width < 1 || template.width > 1000 || template.height != template.rows.size() * 9) {
                throw new IllegalArgumentException("Invalid Rhea template");
            }
            if (template.slots.stream().anyMatch(slot -> slot.placements == null || slot.placements.isEmpty()))
                throw new IllegalArgumentException("Compile this template again with the current Rhea compiler");
            return template;
        } catch (Exception ex) {
            throw new JsonParseException("Cannot read Rhea template", ex);
        }
    }

    /** Finds a live-text region by its authored ID.
     * @param id slot ID
     * @return matching slot
     */
    public Slot slot(String id) {
        return slots.stream().filter(slot -> slot.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown Rhea slot: " + id));
    }

    /** Finds a place for an icon by its authored ID. */
    public Icon icon(String id) {
        return (icons == null ? List.<Icon>of() : icons).stream().filter(icon -> icon.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown Rhea icon: " + id));
    }

    /** Whether the icons folder has an icon with this name. */
    public boolean hasGlyph(String name) { return glyphs != null && glyphs.containsKey(name); }

    /** Character of an icon from the icons folder. */
    String glyph(String name) {
        if (!hasGlyph(name)) throw new IllegalArgumentException("No icon named " + name);
        return glyphs.get(name);
    }

    /** Finds an area by the ID of its action, such as {@code war:12}. */
    public Area area(String action) {
        for (AreaMap map : maps == null ? List.<AreaMap>of() : maps) for (Area area : map.areas())
            if (action.equals(map.id() + ":" + area.id())) return area;
        throw new IllegalArgumentException("Unknown Rhea area: " + action);
    }

    /** Finds a meter or bar chart by its authored ID. */
    public Visual visual(String id) {
        return (visuals == null ? List.<Visual>of() : visuals).stream()
                .filter(visual -> visual.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown Rhea visual: " + id));
    }
}
