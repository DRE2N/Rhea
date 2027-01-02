# Rhea

Create interactive Minecraft dialogs using HTML and CSS. 

https://github.com/user-attachments/assets/64861348-6e6a-445e-9a0b-decf8dedbd85


## Dependency
For a Gradle Kotlin build:

```kotlin
repositories {
    maven("https://repo.erethon.de/snapshots/")
}

dependencies {
    implementation("de.erethon.rhea:Rhea:0.2.0-SNAPSHOT")
}
```
## Example

![Example dialog](examples/simple/preview.png)

The [example plugin](examples/simple/plugin/src/main/java/de/erethon/rhea/example/RheaExamplePlugin.java) opens two pages with `/rheademo`.

### Try it

You need Java 25, Paper 26.3, and Node 22+.

```sh
cd compiler
npm ci
npx playwright install chromium
cd ..
node compiler/rhea.mjs --source examples/simple --output build/simple
./gradlew -p examples/simple/plugin build
```

The example JAR and `rhea-example-pack.zip` land in `examples/simple/plugin/build/libs/`. 
Install the JAR and serve the ZIP as a resourcepack somehow (or add it yourself locally) and then run `/rheademo` to open the UI.

In your own plugin, bundle the generated `templates/` folder and merge `pack/assets/` into your server resource pack.

Package Rhea with your plugin JAR, for example with Shadow.

## HTML markers
Rhea uses some special attributes for binding and layout.

Put these inside a `#rhea-page`:

| Attribute | Use                                              |
| --- |--------------------------------------------------|
| `data-rhea-action="switch:page"` | Clickable area, you can bind actions to this.    |
| `data-rhea-slot="greeting"` | Box for live text.                               |
| `data-rhea-align="center"` | Override the horizontal alignment: left, center, or right. Rhea reads it from your CSS otherwise. |
| `data-rhea-valign="middle"` | Override the vertical alignment: top, middle, or bottom. |
| `data-label="heading"` | Text baked in from `rhea.json`.                  |
| `data-rhea-selected="guide"` | Add `selected` when this key is active.          |
| `data-rhea-meter="stock"` | Area for a live horizontal meter. Add `data-rhea-direction="vertical"` for a vertical one. |
| `data-rhea-icon="good"` | Square place for an icon that is chosen when the page opens. |
| `data-rhea-bars="history"` | Area for two live bar series. Set `data-rhea-points="14"` for the number of pairs. |
| `data-rhea-map="war"` | A map whose areas can have any shape. `data-rhea-shapes="assets/war.json"` names the file with the shapes and `data-rhea-marker="16"` the size of the icons on it. |
| `data-rhea-group` | Texts that belong together, such as a setting and its options. Only used for Bedrock players. |
| `data-rhea-alt="search"` | Name of a button that is only a picture, from `rhea.json`. Only used for Bedrock players. |

- Use CSS to position text. Fonts used for live text need a local TTF `@font-face`. Rhea takes the font, size, and line height from the page. IDs must be unique. Targets must fit on the canvas and not overlap, except a slot inside its action.

- Live text sits where the browser would put it. Rhea reads `text-align` and `align-content` (or the flex equivalents) from the slot, so `text-align: center; align-content: center` centers a button label, however many lines it ends up with. Put the slot on the whole button instead of nudging a smaller box with margins.

- Areas of the page without a background stay transparent in the game.

- Set `"selected": "guide"` on a page in `rhea.json` to select matching elements. You can use an array for multiple keys. The keys are also set on `#rhea-page`, so CSS like `#rhea-page[data-rhea-selected~="guide"]` works. 

- JavaScript, form controls, scrolling, and browser hover effects don't carry over. Rhea essentially takes a screenshot of the page and overlays live text, so you can use CSS to style the page, but not to add interactivity.

- `dialogScale` defaults to 1. Use `"two-thirds"` for the standard Erethon windows or `0.5` for half-size windows. Both scale artwork, live text and controls while keeping the original CSS layout. The two-thirds preset uses a 6× bitmap scale to keep CSS pixel boundaries aligned. Leave at least 18 CSS pixels between stacked button centers so each gets a Minecraft click row. Compact pages support horizontal meters and bar charts. The compiler pads the last row with transparency when needed.

- `renderScale` (1–6) controls sharpness and pack size. 

- Flat parts of the artwork, such as panels and plain backgrounds, are stored at a lower resolution when that changes no pixel by more than `artTolerance` of 255 colour steps. The default is 3, which the eye cannot tell apart and which saves a large part of the pack. `"artTolerance": 0` only shrinks what stays exactly the same.

- The canvas can be up to 1000×720. Its height must be divisible by 9 (Minecraft text line height). A page can set its own `width` and `height` in `rhea.json`.

- Horizontal meters may be up to nine pixels tall; vertical meters are six pixels wide. Bar charts need at least eight pixels per pair and a height divisible by nine. Put ordinary text slots beside them for labels and values.

- All pages share one bitmap font. Artwork that several pages have in common is stored once, on sheets that the client loads as a whole. The compiler caches each page beside the output directory; changing one page's HTML or Markdown does not rebuild other pages.

## Maps

A map is an element with `data-rhea-map` and a file with its areas. Draw the terrain as its CSS background.

```json
{"width": 300, "height": 269, "shapes": [{"id": "12", "marker": [120, 80], "path": "M100 60L140 60L140 100Z"}]}
```

Every area is an action called `map:area`, such as `war:12`, so it takes clicks and hover texts like any other. `area("war:12", Rhea.Area.of(color))` tints it. Add `striped`, `outlined` or `marked` for stripes, a border, or an icon in its middle. An icon called `marker` is painted dark behind the others. The click areas follow the borders in steps of three pixels.

Put the map last in the page, because Bedrock players get its areas as a list of buttons.

## Live pages

Call `live()` on a dialog to keep it up to date while it is open. Rhea opens its `route` again every second and only sends the page if something on it changed, so no refresh button is needed. Show countdowns in minutes, not in seconds. Pages with inputs and Bedrock forms stay as they are.

## Pages on the quick actions key

The client can open a dialog on its own, for example with the quick actions key (G). It gets that dialog before it joins, so the page cannot belong to a player. `standalone` builds one where every click sends an event:

```java
Dialog dialog = rhea.dialog(page, Component.text("Menu"), Component.text("Close"))
    .standalone(true, action -> ClickEvent.custom(Key.key("example", "menu"), BinaryTagHolder.binaryTagHolder("{action:\"" + action + "\"}")));
```

Put it in the dialog registry and in the tag `minecraft:quick_actions`. If it is the only one in the tag, the key opens it directly. In `PlayerCustomClickEvent`, call `rhea.follow(player, "menu", this::openMenu)` and then do what the action stands for. The next page leads back to your menu. The close button sends the action `close`.

Pass `false` instead of `true` for a native form, for players without the resource pack.

## Bedrock players

Bedrock Edition cannot draw the painted pages. Players who join through Geyser and Floodgate get the same page as a native form instead: the text in the order of the HTML, then a button for every bound action. Plugins need no extra code. `Rhea.isPainted(player)` tells who sees the painted pages, for anything else you draw with the resource pack.

- A button is named after the text inside its action. Give picture buttons a `data-rhea-alt`, or a hover text that starts with the name. Meters inside a button are left out.
- Put `data-rhea-group` on a row so its label ends up on the buttons ("Hints: On") or in front of the value ("Level: 12").
- Call `choice(ids, chosen)` for the options of a setting. Two options become one button that switches, more become one button that lists them.
- Actions inside `<nav>` or `<aside>` come last.
- Hover text gets its own page, and links inside live text become buttons.
- A click closes the form. Show the page again if it should stay open.

### Without the resource pack

Java players get the same forms if they declined the server resource pack, or if it failed to load or is still loading. Rhea goes by the last status the client reported. If the server never sent a pack, Rhea assumes it is installed by hand and shows the painted pages.

## Show a Rhea UI

I highly recommend looking at the example plugin for a full working example.

Inside a `JavaPlugin`, with a `Player player`:

```java
Rhea rhea = new Rhea(this);
RheaTemplate page = RheaTemplate.read(this, "rhea/main.json");

rhea.dialog(page, Component.text("Journal"), Component.text("Close"))
    .slot("greeting", Component.text("Hello, " + player.getName()))
    .action("switch:page", clicked -> clicked.sendMessage(Component.text("Guide clicked")))
    .show(player);
```

Bind visual values in the same builder: `.meter("stock", 0.75, NamedTextColor.AQUA)` or `.bars("history", made, used, NamedTextColor.GOLD, NamedTextColor.AQUA)`. Bar values are scaled together; include the actual numbers in nearby text slots.

`.slot(...)` wraps and shortens overflow. 
Translate components on the server first, GlobalTranslator does not support dialogs sadly.

Adventure click and hover events work inside live text too, as you expect.

For pagination, `wrap` returns measured `SlotLine` values. Supply one page of them with the builder:

```java
List<Rhea.SlotLine> lines = rhea.text(articlePage, "article")
    .wrap(article, articlePage.slot("article").width());
int pageSize = articlePage.slot("article").height() / articlePage.slot("article").lineAdvance();

rhea.dialog(articlePage, Component.text("Journal"), Component.text("Close"))
    .lines("article", lines.subList(0, Math.min(pageSize, lines.size())))
    .show(player);
```

For a more custom layout: `new Rhea.SlotLine(component, measuredWidth)`.

## Input forms

HTML form controls do not work in the game. Use native Minecraft inputs instead: they appear below the page, and `submit` adds the button that reads them.

```java
void edit(Player player, String name, Component error) {
    rhea.dialog(page, Component.text("Edit character"), Component.text("Cancel"))
        .slot("note", error != null ? error : Component.text("This is how others see you."))
        .inputs(List.of(
            DialogInput.text("name", Component.text("Name")).initial(name).maxLength(32).build(),
            DialogInput.bool("public", Component.text("Show to everyone")).initial(true).build()))
        .submit(Component.text("Save"), (clicked, response) -> {
            String typed = response.getText("name");
            if (typed == null || typed.isBlank()) {
                edit(clicked, "", Component.text("Enter a name.", NamedTextColor.RED));
                return;
            }
            save(clicked, typed.strip(), Boolean.TRUE.equals(response.getBoolean("public")));
        })
        .show(player);
}
```

- `DialogInput` is part of Paper and also has `singleOption` for a choice and `numberRange` for a slider. Read them with `getText` and `getFloat`.
- The window closes before the callback runs. To report a mistake, open the page again with the message in a slot and the typed values as `initial`, as above.
- Check every value on the server. A changed client can send anything, and a value can be `null`.
- The inputs always sit below the page, so keep the page short enough to leave room for them.
- Pages with inputs are not updated by `live()`, as that would discard what the player typed.
- Bedrock players get the same inputs in their form.

For a single question, `RheaPrompt.input` shows a title and text above the inputs.

## Icons, meter parts and hover cards

Set `"icons": "icons"` in `rhea.json` to a folder of square SVGs drawn in white. Their file names are the icon names. Mark places with `data-rhea-icon` and fill them with `.icon("good", "bread", NamedTextColor.WHITE)`; the color tints the icon. Icons and meters may sit inside an action. Bedrock forms leave icons out, so always put the name or value in a text slot as well.

A horizontal meter can have several colored parts: `.meter("people", List.of(new Rhea.Span(0, 0.4, green), new Rhea.Span(0.4, 0.7, blue)))`. Later parts cover earlier ones, so a thin part can mark a target.

Add a `tooltip` block to `rhea.json` to replace the vanilla hover box on every page of the plugin:

```json
"tooltip": {"title": "assets/Bold.ttf", "body": "assets/Medium.ttf", "size": 9,
  "plain": "assets/paint-tip-plain.png", "card": "assets/paint-tip-card.png"}
```

Both images are square, with a side that is a multiple of 100 pixels. Text hovers get the plain one. `RheaTip` builds a card with a title, icon, values and meters:

```java
page.hover("resource:0", RheaTip.of(Component.text("Bread")).icon("bread", GOLD)
        .value(Component.text("Stock"), Component.text("70 / 500")).meter(0.14, RED));
page.barHovers("history", cards); // one for each pair of bars
```

All texts of a card have to be translated already, because they are measured on the server.

## Back button

Author an element with `data-rhea-action="back"`, usually a small arrow in the header. Rhea binds it on its own: it leads to the page whose click opened this one, or closes the window if a command or an NPC opened it. One page therefore works both ways. The trail is shared between plugins.

Tabs and list pages should not become steps of their own. Give them a common route and say how to open the page with current data:

```java
dialog.route("ledger", clicked -> showOverview(clicked, faction));
```

Inventory menus join in with `rhea.enter(player, "jewellery", this::open)` when they open and `rhea.back(player)` on their back button.

`RheaPrompt` shows notices, lists of choices, confirmations and text prompts. It wraps and pages long texts. Your plugin authors the pages it needs; `RheaPrompt.pages()` lists them, and the Javadoc names their slots and actions.

Basic Javadocs are available [here](https://repo.erethon.de/javadoc/snapshots/de/erethon/rhea/Rhea/0.2.0-SNAPSHOT/raw/de/erethon/rhea/package-summary.html).
