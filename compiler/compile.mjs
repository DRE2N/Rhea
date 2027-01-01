import fs from 'node:fs';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {chromium} from 'playwright';
import {PNG} from 'pngjs';
import {marked} from 'marked';
import {parseCommentedJson} from './json-comments.mjs';

// Inputs and limits
const args = Object.fromEntries(process.argv.slice(2).reduce((pairs, item, i, list) => {
  if (item.startsWith('--')) pairs.push([item.slice(2), list[i + 1]]);
  return pairs;
}, []));
const source = path.resolve(args.source || '.');
const output = path.resolve(args.output || 'build/rhea');

if (output === source || source.startsWith(output + path.sep) ||
    output === process.cwd() || process.cwd().startsWith(output + path.sep) ||
    output === path.parse(output).root)
  throw new Error('Output must not replace the source, working directory, or a parent directory');

const manifest = parseCommentedJson(fs.readFileSync(path.join(source, 'rhea.json'), 'utf8'));
const namespace = manifest.namespace || 'rhea';
const fontId = manifest.fontId || 'ui';
const rowHeight = 9;
// Layout stays in authored CSS pixels. Minecraft can only advance by whole nine-pixel rows.
const dialogScale = manifest.dialogScale === 'two-thirds' ? 2 / 3 : manifest.dialogScale ?? 1;
if (![0.5, 2 / 3, 1].includes(dialogScale)) throw new Error('dialogScale must be 0.5, two-thirds or 1');
// A page may set its own canvas size, so a short prompt does not need a full-size window.
let pageWidth = manifest.width;
let pageHeight = manifest.height;
let width;
let height;
const renderScale = dialogScale === 2 / 3 ? 6 : manifest.renderScale ?? 4;
const bodyFontSize = manifest.bodyFontSize ?? 16;
const bodyFontOversample = manifest.bodyFontOversample ?? 4;
const packVersion = manifest.packVersion ?? [97, 1];
const tooltipSize = manifest.tooltip?.size ?? 9;
// How far a colour value (0–255) of soft artwork may move when it is stored with fewer pixels. 0 keeps every pixel.
const artTolerance = manifest.artTolerance ?? 3;
// The same spacing glyphs as in the page fonts.
const BACKWARDS = {'\uF000': -1, '\uF009': -2, '\uF008': -4, '\uF007': -8, '\uF006': -16, '\uF005': -32, '\uF004': -64, '\uF003': -128, '\uF002': -256, '\uF001': -512};
const iconColumns = 8;
const iconPixels = 96;
const sheetPixels = 1920;

// The atlas has a 256px glyph limit. Keep a little room and convert that
// limit back into dialog pixels before slicing the screenshot.
const maxGlyphWidth = Math.floor(240 / renderScale);
if (!/^[a-z0-9_.-]+$/.test(namespace) || !/^[a-z0-9_.-]+$/.test(fontId) ||
    !Number.isInteger(renderScale) || renderScale < 1 || renderScale > 6 ||
    !Number.isInteger(bodyFontSize) || bodyFontSize < 12 || bodyFontSize > 24 ||
    ![2, 4].includes(bodyFontOversample) ||
    typeof artTolerance !== 'number' || !(artTolerance >= 0 && artTolerance <= 16) ||
    !Array.isArray(packVersion) || packVersion.length !== 2 ||
    !packVersion.every(value => Number.isInteger(value) && value >= 0)) {
  throw new Error('Invalid namespace, font size, renderScale, or artTolerance');
}
function useCanvas(definition) {
  pageWidth = definition.width ?? manifest.width;
  pageHeight = definition.height ?? manifest.height;
  width = Math.ceil(pageWidth * dialogScale);
  height = Math.ceil(pageHeight * dialogScale / rowHeight) * rowHeight;
  if (!Number.isInteger(width) || width < 1 || width > 1000 ||
      !Number.isInteger(height) || height < 1 || height > 720 || pageHeight % rowHeight !== 0)
    throw new Error(`${definition.id}: invalid canvas dimensions; height must be divisible by 9`);
}
if (!Array.isArray(manifest.pages) || manifest.pages.length === 0) throw new Error('No pages declared');

// Output directories and shared glyph state
fs.rmSync(output, {recursive: true, force: true});
const pack = path.join(output, 'pack');
const textureDir = path.join(pack, 'assets', namespace, 'textures', 'font');
// Slices of all pages by content. They end up on shared sheets, never in the pack themselves.
const artworkDir = path.join(output, 'slices');
const fontDir = path.join(pack, 'assets', namespace, 'font');
const templateDir = path.join(output, 'templates');
const previewDir = path.join(output, 'previews');
for (const dir of [textureDir, artworkDir, fontDir, templateDir, previewDir]) fs.mkdirSync(dir, {recursive: true});

const pageIds = new Set();
const fontShifts = new Set();
const slotFonts = new Map();
// Fonts for meters and icons, one per size and position inside a glyph row.
const fillFonts = new Set();
const iconFonts = new Set();
// Drawn maps by fingerprint. Pages with the same map share its fonts.
const drawnMaps = new Map();
const cacheRoot = `${output}-cache`;
const freshPages = new Map();

// Render each page with the same local-asset policy.
const browser = await chromium.launch({headless: true});
const iconImages = new Map();
let context;
try {
  context = await browser.newContext({viewport: {width: manifest.width, height: manifest.height}, deviceScaleFactor: renderScale * dialogScale});
  await context.route('**/*', route => {
    const url = route.request().url();
    if (url.startsWith('file://')) {
      const assetPath = fileURLToPath(url);
      if (assetPath.startsWith(source + path.sep)) route.fulfill({path: assetPath});
      else route.abort();
    } else if (url.startsWith('data:')) route.continue();
    else route.abort();
  });
  const page = await context.newPage();
  const icons = listIcons();

  for (const definition of manifest.pages) {
    // Load page content and apply build-time labels and Markdown.
    const failedAssets = [];
    const onRequestFailed = request => failedAssets.push(`${request.url()}: ${request.failure()?.errorText || 'failed'}`);
    page.on('requestfailed', onRequestFailed);
    const id = definition.id;
    if (!/^[a-z0-9_-]+$/.test(id) || pageIds.has(id)) throw new Error(`Invalid or duplicate page id: ${id}`);
    pageIds.add(id);
    useCanvas(definition);
    await page.setViewportSize({width: pageWidth, height: pageHeight});
    const htmlPath = path.resolve(source, definition.html || manifest.html || 'index.html');
    const markdownPath = definition.markdown ? path.resolve(source, definition.markdown) : null;
    if (!htmlPath.startsWith(source + path.sep) ||
        (markdownPath && !markdownPath.startsWith(path.resolve(source, '..') + path.sep)))
      throw new Error(`Page ${id} escapes source project`);
    const htmlSource = fs.readFileSync(htmlPath, 'utf8');
    if (/<script\b/i.test(htmlSource) || /\bon\w+\s*=/i.test(htmlSource)) throw new Error(`Scripts are unsupported: ${id}`);
    const markdown = markdownPath ? fs.readFileSync(markdownPath, 'utf8') : null;
    const cacheKey = pageKey(definition, htmlPath, markdownPath);
    const cached = path.join(cacheRoot, id);
    const cachedMeta = path.join(cached, 'meta.json');
    if (fs.existsSync(cachedMeta)) {
      const meta = JSON.parse(fs.readFileSync(cachedMeta, 'utf8'));
      if (meta.key === cacheKey) {
        for (const name of ['template.json', 'preview.png']) {
          if (!fs.existsSync(path.join(cached, name))) throw new Error(`${id}: incomplete cached page`);
        }
        fs.copyFileSync(path.join(cached, 'template.json'), path.join(templateDir, `${id}.json`));
        fs.copyFileSync(path.join(cached, 'preview.png'), path.join(previewDir, `${id}.png`));
        fs.cpSync(path.join(cached, 'textures'), artworkDir, {recursive: true});
        for (const entry of meta.slotFonts) slotFonts.set(entry.key, {source: entry.source, size: entry.size});
        for (const shift of meta.fontShifts) fontShifts.add(shift);
        for (const name of meta.fillFonts) fillFonts.add(name);
        for (const name of meta.iconFonts) iconFonts.add(name);
        for (const key of meta.maps) restoreMap(key);
        console.log(`Reused ${id}`);
        continue;
      }
    }
    const pageSlotKeys = new Set();
    const pageShifts = new Set();
    const pageTextures = new Set();
    const selected = selectedKeys(definition);
    await page.goto(pathToFileURL(htmlPath).href);
    await page.evaluate(({definition, selected, article}) => {
      document.documentElement.lang = definition.locale;
      const canvas = document.querySelector('#rhea-page');
      if (!canvas) throw new Error('Missing #rhea-page');
      canvas.setAttribute('data-rhea-selected', selected.join(' '));
      if (definition.chapter !== undefined) canvas.dataset.chapter = definition.chapter;
      document.querySelectorAll('[data-label]').forEach(node => {
        const key = node.getAttribute('data-label');
        if (!(key in (definition.labels || {}))) throw new Error(`Missing label: ${key}`);
        node.textContent = definition.labels[key];
      });
      document.querySelectorAll('[data-rhea-alt]').forEach(node => {
        const key = node.getAttribute('data-rhea-alt');
        if (!(key in (definition.labels || {}))) throw new Error(`Missing label: ${key}`);
        node.setAttribute('data-rhea-alt', definition.labels[key]);
      });
      canvas.querySelectorAll('[data-rhea-selected], [data-chapter]').forEach(node => {
        const keys = (node.getAttribute('data-rhea-selected') ?? node.getAttribute('data-chapter')).trim().split(/\s+/);
        node.classList.toggle('selected', keys.some(key => selected.includes(key)));
      });
      if (article !== null) {
        const slot = document.querySelector('[data-rhea-slot="article"]');
        if (!slot) throw new Error('Markdown preview requires an article slot');
        slot.innerHTML = article;
      }
    }, {definition, selected, article: markdown === null ? null : marked.parse(markdown.replace(/^# .+\r?\n/, '')
      .replaceAll('{{player}}', definition.locale === 'de' ? 'Reisende' : 'Traveller')
      .replaceAll('<', '&lt;'), {async: false})});
    await page.evaluate(() => document.fonts.ready);
    if (failedAssets.length) throw new Error(`${id}: missing or blocked assets: ${failedAssets.join('; ')}`);
    page.off('requestfailed', onRequestFailed);

    // Capture click targets and live-text placement from the browser layout.
    const geometry = await page.evaluate(() => {
      const canvas = document.getElementById('rhea-page');
      if (!canvas) throw new Error('Missing #rhea-page');
      const base = canvas.getBoundingClientRect();

      const rect = node => {
        const r = node.getBoundingClientRect();
        // Browser geometry can be fractional; Minecraft hit boxes use whole dialog pixels.
        return {x: Math.round(r.x - base.x), y: Math.round(r.y - base.y), width: Math.round(r.width), height: Math.round(r.height)};
      };

      // Live text wraps and aligns between the left and right padding. The baseline
      // probe already covers the vertical padding.
      const textRect = node => {
        const style = getComputedStyle(node);
        const inset = side => Number.parseFloat(style[`padding${side}`]) + Number.parseFloat(style[`border${side}Width`]);
        const box = rect(node), left = Math.round(inset('Left')), right = Math.round(inset('Right'));
        return {...box, x: box.x + left, width: box.width - left - right};
      };

      // Where the browser puts the baseline of a single line in this slot. Live text
      // is placed on the same baseline, so padding, flex, and line height all count.
      const baseline = node => {
        const content = [...node.childNodes];
        // No span: rules of the page for its labels would move the probe.
        const probe = document.createElement('rhea-probe');
        const marker = document.createElement('rhea-probe-end');
        marker.style.cssText = 'display:inline-block;width:0;height:0;margin:0;padding:0;border:0';
        probe.append('Hg', marker);
        node.replaceChildren(probe);
        try {
          return marker.getBoundingClientRect().bottom - node.getBoundingClientRect().top;
        } finally {
          node.replaceChildren(...content);
        }
      };

      // Alignment comes from the page's CSS, so the preview and the game agree.
      const alignment = node => {
        const style = getComputedStyle(node);
        const flex = style.display.endsWith('flex');
        const row = flex && !style.flexDirection.startsWith('column');
        const horizontal = !flex ? style.textAlign : row ? style.justifyContent : style.alignItems;
        const vertical = !flex ? style.alignContent : row ? style.alignItems : style.justifyContent;
        const side = value => /center/.test(value) ? 'center' : /right|end/.test(value) ? 'right' : 'left';
        return {
          align: node.getAttribute('data-rhea-align') ||
            (side(horizontal) === 'left' ? side(style.textAlign) : side(horizontal)),
          valign: node.getAttribute('data-rhea-valign') ||
            ({left: 'top', center: 'middle', right: 'bottom'})[side(vertical)]
        };
      };

      const fontStyle = node => {
        const style = getComputedStyle(node);
        const families = style.fontFamily.match(/"[^"]+"|'[^']+'|[^,]+/g)
          .map(value => value.trim().replace(/^['"]|['"]$/g, '').toLowerCase());
        const cssWeight = value => value === 'bold' ? 700 : value === 'normal' || !value ? 400 : Number(value);
        const weight = cssWeight(style.fontWeight);
        const faces = [...document.styleSheets].flatMap(sheet => [...sheet.cssRules]
          .filter(rule => rule.type === CSSRule.FONT_FACE_RULE)
          .map(rule => ({rule, href: sheet.href})));
        const face = families.flatMap(family => faces.filter(({rule}) =>
          rule.style.fontFamily.replace(/^['"]|['"]$/g, '').toLowerCase() === family))
          .find(({rule}) => {
            const weights = (rule.style.fontWeight || '400').split(/\s+/).map(cssWeight);
            const matchingWeight = weights.length === 1 ? weights[0] === weight : weights[0] <= weight && weight <= weights[1];
            return matchingWeight && (rule.style.fontStyle || 'normal') === style.fontStyle;
          });
        if (!face) throw new Error(`No local @font-face matches ${style.fontFamily} weight ${weight}`);
        const sources = [...face.rule.style.getPropertyValue('src').matchAll(/url\(["']?([^"')]+)["']?\)/g)]
          .map(match => match[1]);
        const fontFile = sources.find(value => /\.ttf(?:[?#].*)?$/i.test(value));
        if (!fontFile) throw new Error(`Live text needs a local TTF in @font-face for ${style.fontFamily}`);
        const size = Number.parseFloat(style.fontSize);
        const lineHeight = Number.parseFloat(style.lineHeight);
        if (!Number.isFinite(size))
          throw new Error(`Use a pixel font-size on live text slot ${node.dataset.rheaSlot}`);
        return {fontUrl: new URL(fontFile, face.href || document.baseURI).href, fontSize: size,
          lineHeight: Math.round(Number.isFinite(lineHeight) ? lineHeight : size * 1.2)};
      };

      // The page as plain text and buttons in reading order, for players whose game cannot draw it.
      const groups = [...document.querySelectorAll('[data-rhea-group]')];
      const outline = [];
      for (const node of canvas.querySelectorAll('[data-rhea-action], [data-rhea-slot], [data-label], [data-rhea-meter], [data-rhea-bars], [data-rhea-map]')) {
        if (!node.getClientRects().length) continue;
        const group = groups.indexOf(node.closest('[data-rhea-group]'));
        const add = (type, id, text) => outline.push({type, id, text,
          action: node.closest('[data-rhea-action]')?.getAttribute('data-rhea-action'),
          group: group < 0 ? undefined : group, nav: node.closest('nav, aside') ? true : undefined});
        if (node.hasAttribute('data-rhea-action'))
          add('action', node.getAttribute('data-rhea-action'), node.getAttribute('data-rhea-alt') || undefined);
        if (node.hasAttribute('data-rhea-slot')) add('slot', node.getAttribute('data-rhea-slot'));
        else if (node.hasAttribute('data-label')) add('label', undefined, node.textContent.trim());
        if (node.hasAttribute('data-rhea-map')) add('map', node.getAttribute('data-rhea-map'));
        if (node.hasAttribute('data-rhea-meter') || node.hasAttribute('data-rhea-bars'))
          add('visual', node.getAttribute('data-rhea-meter') || node.getAttribute('data-rhea-bars'));
      }

      return {
        canvas: rect(canvas),
        outline,
        actions: [...document.querySelectorAll('[data-rhea-action]')].filter(node => node.getClientRects().length).map(node => ({
          id: node.getAttribute('data-rhea-action'), ...rect(node)
        })),
        slots: [...document.querySelectorAll('[data-rhea-slot]')].filter(node => node.getClientRects().length).map(node => ({
          id: node.getAttribute('data-rhea-slot'), ...alignment(node),
          baseline: baseline(node), ...fontStyle(node), ...textRect(node)
        })),
        visuals: [...document.querySelectorAll('[data-rhea-meter], [data-rhea-bars]')].filter(node => node.getClientRects().length).map(node => ({
          id: node.getAttribute('data-rhea-meter') || node.getAttribute('data-rhea-bars'),
          kind: node.hasAttribute('data-rhea-bars') ? 'bars' : (node.getAttribute('data-rhea-direction') || 'horizontal'),
          points: Number(node.getAttribute('data-rhea-points') || 14), ...rect(node)
        })),
        icons: [...document.querySelectorAll('[data-rhea-icon]')].filter(node => node.getClientRects().length).map(node => ({
          id: node.getAttribute('data-rhea-icon'), ...rect(node)
        })),
        maps: [...document.querySelectorAll('[data-rhea-map]')].filter(node => node.getClientRects().length).map(node => ({
          id: node.getAttribute('data-rhea-map'), source: node.getAttribute('data-rhea-shapes'),
          marker: Number(node.getAttribute('data-rhea-marker') || 16), ...rect(node)
        }))
      };
    });
    validateGeometry(id, geometry, pageWidth, pageHeight);
    if (dialogScale < 1) compactGeometry(id, geometry);

    // Meters and icons get a font that draws them at their exact position.
    const pageFillFonts = new Set(), pageIconFonts = new Set();
    for (const visual of geometry.visuals) if (visual.kind === 'horizontal') {
      const {row, offset} = glyphRow(visual.y, visual.height);
      visual.row = row;
      visual.font = placedFont('fill', visual.height, offset);
      pageFillFonts.add(visual.font);
    }
    for (const icon of geometry.icons) {
      const {row, offset} = glyphRow(icon.y, icon.height);
      icon.row = row;
      icon.font = placedFont('icons', icon.height, offset);
      pageIconFonts.add(icon.font);
    }
    if (geometry.icons.length && !icons.size) throw new Error(`${id}: data-rhea-icon needs an "icons" folder in rhea.json`);
    pageFillFonts.forEach(name => fillFonts.add(name));
    pageIconFonts.forEach(name => iconFonts.add(name));

    // The areas of a map are actions of their own, but their click areas follow their borders.
    const maps = [];
    const pageMaps = [];
    for (const map of geometry.maps) {
      const {key, drawn} = await drawMap(id, map);
      pageMaps.push(key);
      const areas = drawn.areas.map(area => {
        const mark = size => {
          const y = Math.round(area.marker[1] - size / 2);
          const {row, offset} = glyphRow(y, size);
          const font = placedFont('icons', size, offset);
          pageIconFonts.add(font);
          iconFonts.add(font);
          return {x: Math.round(area.marker[0] - size / 2), row, width: size, font};
        };
        const size = Math.round(map.marker * dialogScale);
        return {...area, marker: icons.size ? mark(size) : undefined, plate: icons.size ? mark(size + 4) : undefined};
      });
      maps.push({id: map.id, row: drawn.row, font: `map_${key}`, hitFont: `map_${key}_hits`, areas});
      geometry.outline = geometry.outline.flatMap(item => item.type === 'map' && item.id === map.id
        ? areas.map(area => ({...item, type: 'area', id: `${map.id}:${area.id}`})) : [item]);
    }

    // Register the exact CSS font used by each live slot.
    for (const slot of geometry.slots) {
      if (!slot.fontUrl.startsWith('file://')) throw new Error(`${id}: slot ${slot.id} needs a local @font-face`);
      const fontSource = fileURLToPath(slot.fontUrl);
      if (!fontSource.startsWith(source + path.sep) || !fs.existsSync(fontSource))
        throw new Error(`${id}: font for ${slot.id} must be an existing file inside the source folder`);
      const key = createHash('sha256').update(fs.readFileSync(fontSource)).update(`:${slot.fontSize}:${bodyFontOversample}`)
        .digest('hex').slice(0, 12);
      slot.font = `slot_${key}`;
      slot.fontFile = `slot_${key}${path.extname(fontSource).toLowerCase()}`;
      slot.fontSize = Number(slot.fontSize);
      slot.fontOversample = bodyFontOversample;
      delete slot.fontUrl;
      if (!slotFonts.has(key)) slotFonts.set(key, {source: fontSource, size: slot.fontSize});
      pageSlotKeys.add(key);
      slot.placements = placeLines(slot);
      for (const {shift} of slot.placements.flat()) if (shift !== 0) {
        fontShifts.add(`${key}:${shift}`);
        pageShifts.add(`${key}:${shift}`);
      }
      slot.placements = slot.placements.map(lines => lines.map(({row, shift}) => ({row, font: shiftedFont(slot.font, shift)})));
      delete slot.baseline;
      delete slot.valign;
    }

    // Save the readable preview, then blank live text for the pack artwork.
    const preview = await page.locator('#rhea-page').screenshot({animations: 'disabled', omitBackground: true});
    fs.writeFileSync(path.join(previewDir, `${id}.png`), preview);
    await page.evaluate(() => { document.querySelectorAll('[data-rhea-slot]').forEach(node => node.innerHTML = ''); });
    const bitmap = PNG.sync.read(await page.locator('#rhea-page').screenshot({animations: 'disabled', omitBackground: true}));
    if (bitmap.width !== Math.round(pageWidth * dialogScale * renderScale) || bitmap.height !== Math.round(pageHeight * dialogScale * renderScale))
      throw new Error(`Unexpected screenshot dimensions for ${id}`);

    // The final half row is transparent when the original has an odd number of rows.
    if (bitmap.height < height * renderScale || bitmap.width < width * renderScale) {
      const padded = Buffer.alloc(width * height * renderScale * renderScale * 4);
      const stride = bitmap.width * 4;
      for (let y = 0; y < bitmap.height; y++)
        bitmap.data.copy(padded, y * width * renderScale * 4, y * stride, (y + 1) * stride);
      bitmap.width = width * renderScale;
      bitmap.data = padded;
    }

    // Slice nine-pixel rows at action edges to preserve click hit boxes.
    const rows = [];
    for (let y = 0; y < height; y += rowHeight) {
      // One bitmap-font line is nine pixels high. A glyph can have only one
      // click event, so action edges must become slice boundaries.
      const active = geometry.actions.filter(a => a.y < y + rowHeight && a.y + a.height > y).sort((a, b) => a.x - b.x);
      for (let i = 1; i < active.length; i++) {
        if (active[i].x < active[i - 1].x + active[i - 1].width)
          throw new Error(`${id}: actions ${active[i - 1].id} and ${active[i].id} share glyph row ${y}; increase vertical spacing`);
      }
      const boundaries = [0, ...active.flatMap(a => [a.x, a.x + a.width]), width]
        .sort((a, b) => a - b);
      const segments = [];
      for (let b = 0; b < boundaries.length - 1; b++) {
        const start = boundaries[b];
        const boundary = boundaries[b + 1];
        if (boundary <= start) continue;
        const action = active.find(a => a.x <= start && a.x + a.width >= boundary);
        for (let x = start; x < boundary; x += maxGlyphWidth) {
          const end = Math.min(boundary, x + maxGlyphWidth);
          const pixelWidth = (end - x) * renderScale;
          const piece = new PNG({width: pixelWidth, height: rowHeight * renderScale});
          // Copy this logical slice out of Chromium's scaled RGBA screenshot.
          for (let py = 0; py < rowHeight * renderScale; py++) {
            const from = (((y * renderScale) + py) * bitmap.width + x * renderScale) * 4;
            bitmap.data.copy(piece.data, py * pixelWidth * 4, from, from + pixelWidth * 4);
          }
          // Minecraft trims empty columns off the right of a glyph, which would pull
          // the rest of the row left. An invisible pixel keeps the full width.
          const guard = pixelWidth * 4 - 1;
          if (piece.data[guard] === 0) piece.data[guard] = 1;
          // Pages share most of their artwork, so slices are named by content and stored once.
          const filename = `${createHash('sha256').update(`${pixelWidth}:`).update(piece.data).digest('hex').slice(0, 20)}.png`;
          const texture = path.join(artworkDir, filename);
          if (!fs.existsSync(texture)) fs.writeFileSync(texture, PNG.sync.write(piece, {deflateLevel: 9}));
          pageTextures.add(filename);
          // The glyph is only known once all pages are drawn, see writeArtFont.
          segments.push({glyph: filename, action: action?.id || null});
        }
      }
      rows.push(segments);
    }

    fs.writeFileSync(path.join(templateDir, `${id}.json`), JSON.stringify({
      id, namespace, font: `${namespace}:${fontId}_art`, width, height, rows, slots: geometry.slots,
      visuals: geometry.visuals, icons: geometry.icons, glyphs: Object.fromEntries(icons),
      tooltip: manifest.tooltip ? {size: tooltipSize, oversample: bodyFontOversample} : undefined,
      maps, actions: [...geometry.actions.map(a => a.id), ...maps.flatMap(map => map.areas.map(area => `${map.id}:${area.id}`))],
      outline: geometry.outline
    }));
    freshPages.set(id, {key: cacheKey, slotKeys: pageSlotKeys, shifts: pageShifts, textures: pageTextures,
      fillFonts: pageFillFonts, iconFonts: pageIconFonts, maps: pageMaps});
    console.log(`Compiled ${id}: ${rows.length} rows, ${geometry.actions.length} actions`);
  }

  for (const [id, meta] of freshPages) {
    const cached = path.join(cacheRoot, id);
    fs.rmSync(cached, {recursive: true, force: true});
    fs.mkdirSync(cached, {recursive: true});
    fs.copyFileSync(path.join(templateDir, `${id}.json`), path.join(cached, 'template.json'));
    fs.copyFileSync(path.join(previewDir, `${id}.png`), path.join(cached, 'preview.png'));
    fs.mkdirSync(path.join(cached, 'textures'));
    for (const name of meta.textures) fs.copyFileSync(path.join(artworkDir, name), path.join(cached, 'textures', name));
    fs.writeFileSync(path.join(cached, 'meta.json'), JSON.stringify({key: meta.key,
      slotFonts: [...meta.slotKeys].map(key => ({key, ...slotFonts.get(key)})), fontShifts: [...meta.shifts],
      fillFonts: [...meta.fillFonts], iconFonts: [...meta.iconFonts], maps: meta.maps}));
  }

  writeArtFont();

  if (manifest.tooltip) await writeTooltip(icons);
  for (const name of fillFonts) writeFillFont(name);
  for (const name of iconFonts) await writeIconFont(name, icons);

  // Legacy body font and fonts discovered from live slots
  if (manifest.bodyFont) {
    const fontSource = path.resolve(source, manifest.bodyFont);
    const fontTarget = path.join(pack, 'assets', namespace, 'font', 'body.ttf');
    fs.copyFileSync(fontSource, fontTarget);
    if (manifest.bodyFontLicense) {
      fs.mkdirSync(path.join(pack, 'LICENSES'), {recursive: true});
      fs.copyFileSync(path.resolve(source, manifest.bodyFontLicense),
        path.join(pack, 'LICENSES', 'OFL-body-font.txt'));
    }
    const bodyProvider = shift => JSON.stringify({providers: [{type: 'ttf', file: `${namespace}:body.ttf`,
      shift: [0, shift], size: bodyFontSize, oversample: bodyFontOversample}]});
    fs.writeFileSync(path.join(fontDir, 'body.json'), bodyProvider(0));
  }

  for (const [key, entry] of slotFonts) {
    const name = `slot_${key}`;
    const filename = `${name}${path.extname(entry.source).toLowerCase()}`;
    fs.copyFileSync(entry.source, path.join(fontDir, filename));
    const runtimeDir = path.join(templateDir, 'fonts');
    fs.mkdirSync(runtimeDir, {recursive: true});
    fs.copyFileSync(entry.source, path.join(runtimeDir, filename));
    const provider = shift => JSON.stringify({providers: [{type: 'ttf', file: `${namespace}:${filename}`,
      shift: [0, shift], size: entry.size, oversample: bodyFontOversample}]});
    fs.writeFileSync(path.join(fontDir, `${name}.json`), provider(0));
    for (const item of fontShifts) {
      const [fontKey, value] = item.split(':');
      if (fontKey !== key) continue;
      const shift = Number(value);
      fs.writeFileSync(path.join(fontDir, `${shiftedFont(name, shift)}.json`), provider(shift));
    }
  }

  // Pack metadata
  fs.writeFileSync(path.join(output, 'pack.mcmeta'), JSON.stringify({pack: {
    description: manifest.packDescription || 'Rhea dialog assets', min_format: packVersion, max_format: packVersion
  }}));
  fs.writeFileSync(path.join(output, 'manifest.json'), JSON.stringify({namespace, renderScale, packVersion, pages: [...pageIds]}));
} finally {
  await browser.close();
}

// The glyph row a shape ends in, because later rows paint over earlier ones, and its top inside that row.
function glyphRow(y, height) {
  const row = Math.floor((y + height - 1) / rowHeight);
  return {row, offset: y - row * rowHeight};
}

function placedFont(kind, size, offset) {
  return `${kind}_${size}_${offset < 0 ? 'm' : 'p'}${Math.abs(offset)}`;
}

function placement(name) {
  const [, size, sign, offset] = name.match(/_(\d+)_([pm])(\d+)$/);
  return {size: Number(size), offset: Number(offset) * (sign === 'm' ? -1 : 1)};
}

function writeFont(name, providers) {
  fs.writeFileSync(path.join(fontDir, `${name}.json`), JSON.stringify({providers}));
}

// Minecraft keeps a lookup table of about 20 KB and an image of its own for every bitmap provider, no matter how few
// glyphs it has. Glyphs therefore share sheets, one kind of sheet per width.
function writeSheets(glyphs, folder, name) {
  // Glyphs with fewer pixels per dialog pixel have lower cells, see shrink. A provider stretches them to the same row.
  const bySize = Map.groupBy(glyphs, ({png}) => png.height * 1000 + png.width);
  const providers = [];
  for (const group of [...bySize].sort((a, b) => Math.floor(b[0] / 1000) - Math.floor(a[0] / 1000) || a[0] - b[0]).map(entry => entry[1])) {
    const cellWidth = group[0].png.width, cellHeight = group[0].png.height;
    const columns = Math.floor(sheetPixels / cellWidth);
    const perSheet = columns * Math.floor(sheetPixels / cellHeight);
    const size = cellHeight === rowHeight * renderScale ? cellWidth : `${cellWidth}x${cellHeight}`;
    for (let start = 0; start < group.length; start += perSheet) {
      const cells = group.slice(start, start + perSheet);
      const used = Math.min(columns, cells.length);
      const sheet = new PNG({width: used * cellWidth, height: Math.ceil(cells.length / used) * cellHeight});
      cells.forEach(({png}, index) => PNG.bitblt(png, sheet, 0, 0, cellWidth, cellHeight,
        index % used * cellWidth, Math.floor(index / used) * cellHeight));
      const filename = `${name}_${size}_${start / perSheet}.png`;
      fs.writeFileSync(path.join(folder, filename), PNG.sync.write(sheet, {deflateLevel: 9}));
      const chars = [];
      for (let i = 0; i < cells.length; i += used)
        chars.push(cells.slice(i, i + used).map(({glyph}) => glyph).join('') + '\0'.repeat(Math.max(0, i + used - cells.length)));
      // Seven-pixel ascent puts the nine-pixel strip on the dialog text baseline.
      providers.push({type: 'bitmap', file: `${namespace}:font/${filename}`, ascent: 7, height: rowHeight, chars});
    }
  }
  return providers;
}

// Backgrounds, gradients and enlarged pictures have no detail at full scale. Such a slice is stored with fewer pixels,
// and Minecraft stretches it over the same row. A slice only shrinks if no colour value moves by more than artTolerance,
// so frames, icons and sharp edges keep every pixel. The client holds all sheets in memory, not only the download.
function shrink(png) {
  if (!artTolerance) return png;
  for (let factor = renderScale; factor > 1; factor--) {
    if (renderScale % factor) continue;
    const small = shrunk(png, factor);
    if (small) return small;
  }
  return png;
}

function shrunk(png, factor) {
  const width = png.width / factor, height = png.height / factor, from = png.data;
  if (!Number.isInteger(width) || !Number.isInteger(height)) return null;
  const small = new PNG({width, height}), to = small.data, area = factor * factor;
  for (let y = 0; y < height; y++) for (let x = 0; x < width; x++) {
    // Colours are averaged and compared as they are drawn, weighted by their opacity.
    let red = 0, green = 0, blue = 0, alpha = 0;
    for (let py = 0; py < factor; py++) for (let px = 0; px < factor; px++) {
      const at = ((y * factor + py) * png.width + x * factor + px) * 4, a = from[at + 3];
      red += from[at] * a; green += from[at + 1] * a; blue += from[at + 2] * a; alpha += a;
    }
    const at = (y * width + x) * 4, a = Math.round(alpha / area);
    to[at] = alpha ? Math.round(red / alpha) : 0;
    to[at + 1] = alpha ? Math.round(green / alpha) : 0;
    to[at + 2] = alpha ? Math.round(blue / alpha) : 0;
    to[at + 3] = a;
    for (let py = 0; py < factor; py++) for (let px = 0; px < factor; px++) {
      const old = ((y * factor + py) * png.width + x * factor + px) * 4, b = from[old + 3];
      if (Math.abs(b - a) > artTolerance) return null;
      for (let channel = 0; channel < 3; channel++)
        if (Math.abs(from[old + channel] * b - to[at + channel] * a) > artTolerance * 255) return null;
    }
  }
  // The invisible pixel that keeps the full width, see the slicing above.
  if (to[to.length - 1] === 0) to[to.length - 1] = 1;
  return small;
}

// One font with the artwork of all pages, so that a slice they share is loaded once.
function writeArtFont() {
  const pages = [...pageIds].map(id => path.join(templateDir, `${id}.json`));
  const templates = pages.map(file => JSON.parse(fs.readFileSync(file, 'utf8')));
  const names = [...new Set(templates.flatMap(page => page.rows.flat().map(segment => segment.glyph)))].sort();
  if (names.length > 0xFFFE) throw new Error('Too many different slices for one font');
  const glyphs = new Map(names.map((name, index) => [name, String.fromCodePoint(0xF0000 + index)]));
  for (const [index, page] of templates.entries()) {
    for (const segment of page.rows.flat()) segment.glyph = glyphs.get(segment.glyph);
    fs.writeFileSync(pages[index], JSON.stringify(page));
  }
  const slices = names.map(name => ({glyph: glyphs.get(name), png: shrink(PNG.sync.read(fs.readFileSync(path.join(artworkDir, name))))}));
  const stored = slices.reduce((sum, {png}) => sum + png.width * png.height, 0);
  const drawn = slices.reduce((sum, {png}) => sum + png.width * png.height * (rowHeight * renderScale / png.height) ** 2, 0);
  if (drawn) console.log(`Artwork: ${slices.length} slices, ${Math.round(100 - 100 * stored / drawn)}% of their pixels saved`);

  // Reusable white shapes for vertical meters and bars are tinted by the runtime. Their fixed codepoints are apart
  // from those of the slices, so page edits cannot move them.
  const shapes = [];
  const shape = (codepoint, logicalWidth, filledHeight) => {
    const png = new PNG({width: logicalWidth * renderScale, height: rowHeight * renderScale});
    png.data.fill(255, (rowHeight - filledHeight) * renderScale * png.width * 4);
    shapes.push({glyph: String.fromCodePoint(codepoint), png});
  };
  for (let filled = 1; filled <= 9; filled++) {
    shape(0xF80F + filled, 6, filled);
    shape(0xF81F + filled, 4, filled);
  }

  // The bitmap font adds one pixel of advance after each segment.
  // Space-provider advances undo the one-pixel bitmap padding and place live text.
  const spacing = {'\uF000': -1, '\uF001': -512, '\uF002': -256,
    '\uF003': -128, '\uF004': -64, '\uF005': -32, '\uF006': -16,
    '\uF007': -8, '\uF008': -4, '\uF009': -2, '\uF00A': 1,
    '\uF00B': 2, '\uF00C': 4, '\uF00D': 8, '\uF00E': 16,
    '\uF00F': 32, '\uF010': 64, '\uF011': 128, '\uF012': 256,
    '\uF013': 512, '\uF014': -0.5, '\uF015': 0.5,
    '\uF016': -0.25, '\uF017': 0.25};
  writeFont(`${fontId}_art`, [{type: 'space', advances: spacing},
    ...writeSheets(slices, textureDir, 'art'), ...writeSheets(shapes, textureDir, 'shapes')]);
  fs.rmSync(artworkDir, {recursive: true});
}

// White bars of 1, 2, 4 ... 32 pixels. Their image also covers the row above, so a bar can cross two rows.
function writeFillFont(name) {
  const {size, offset} = placement(name);
  const widths = [1, 2, 4, 8, 16, 32];
  const png = new PNG({width: widths.length * 32, height: 2 * rowHeight});
  for (const [index, width] of widths.entries()) for (let y = rowHeight + offset; y < rowHeight + offset + size; y++)
    png.data.fill(255, (y * png.width + index * 32) * 4, (y * png.width + index * 32 + width) * 4);
  const filename = `${name}.png`;
  fs.writeFileSync(path.join(textureDir, filename), PNG.sync.write(png));
  writeFont(name, [{type: 'bitmap', file: `${namespace}:font/${filename}`, ascent: 7 + rowHeight, height: 2 * rowHeight,
    chars: [String.fromCodePoint(...widths.map((_, index) => 0xF800 + index))]}]);
}

function iconFiles() {
  const folder = path.resolve(source, manifest.icons);
  if (!folder.startsWith(source + path.sep)) throw new Error('The icons folder must be inside the source folder');
  const files = fs.readdirSync(folder).filter(file => /\.(svg|png)$/i.test(file)).sort();
  if (!files.length) throw new Error('The icons folder has no SVG or PNG files');
  return files.map(file => path.join(folder, file));
}

function listIcons() {
  const glyphs = new Map();
  if (!manifest.icons) return glyphs;
  for (const [index, file] of iconFiles().entries()) {
    const name = path.basename(file).replace(/\.\w+$/, '');
    if (!/^[a-z0-9_]+$/.test(name) || glyphs.has(name)) throw new Error(`Invalid or duplicate icon name: ${path.basename(file)}`);
    glyphs.set(name, String.fromCodePoint(0xE000 + index));
  }
  return glyphs;
}

// All icons side by side. Every font has a sheet of its own, so large icons get fewer pixels per dialog pixel.
function iconScale(size) { return Math.min(renderScale, Math.ceil(iconPixels / size)); }

async function drawIcons(size) {
  if (iconImages.has(size)) return iconImages.get(size);
  const files = iconFiles(), pixels = size * iconScale(size), scale = renderScale * dialogScale;
  const canvas = await context.newPage();
  await canvas.setViewportSize({width: Math.ceil(iconColumns * pixels / scale), height: Math.ceil(Math.ceil(files.length / iconColumns) * pixels / scale)});
  await canvas.goto(pathToFileURL(path.resolve(source, manifest.pages[0].html || manifest.html || 'index.html')).href);
  await canvas.evaluate(async ({urls, size, columns}) => {
    document.documentElement.style.background = document.body.style.background = 'transparent';
    document.body.replaceChildren(...urls.map((url, index) => {
      const image = new Image();
      image.src = url;
      image.style.cssText = `position:fixed;left:${index % columns * size}px;top:${Math.floor(index / columns) * size}px;width:${size}px;height:${size}px;object-fit:contain`;
      return image;
    }));
    await Promise.all([...document.images].map(image => image.decode()));
  }, {urls: files.map(file => pathToFileURL(file).href), size: pixels / scale, columns: iconColumns});
  const image = PNG.sync.read(await canvas.screenshot({omitBackground: true}));
  await canvas.close();
  iconImages.set(size, image);
  return image;
}

async function writeIconFont(name, icons, ascent = 7 - placement(name).offset) {
  const {size} = placement(name);
  const image = await drawIcons(size);
  // A glyph must not start above its cell, so cells get room below the icon when it sits high.
  const height = Math.max(size, ascent), pixels = size * iconScale(size), cell = height * iconScale(size);
  const chars = [...icons.values()];
  const sheet = new PNG({width: iconColumns * pixels, height: Math.ceil(chars.length / iconColumns) * cell});
  for (const index of chars.keys()) {
    const left = index % iconColumns * pixels, line = Math.floor(index / iconColumns);
    PNG.bitblt(image, sheet, left, line * pixels, pixels, pixels, left, line * cell);
    // Minecraft trims empty columns, so an invisible pixel keeps every icon equally wide.
    const guard = (line * cell * sheet.width + left + pixels - 1) * 4 + 3;
    if (sheet.data[guard] === 0) sheet.data[guard] = 1;
  }
  fs.writeFileSync(path.join(textureDir, `${name}.png`), PNG.sync.write(sheet, {deflateLevel: 9}));
  const rows = [];
  for (let i = 0; i < chars.length; i += iconColumns) rows.push(chars.slice(i, i + iconColumns).join('').padEnd(iconColumns, '\0'));
  writeFont(name, [{type: 'bitmap', file: `${namespace}:font/${name}.png`, ascent, height, chars: rows}]);
}

// Draws the areas of a map as white glyphs that the plugin tints: one for the area, one for stripes and one for its outline.
// Each is cut into glyph rows, so that markers can lie on top. The click areas are separate, because a glyph is always
// clicked as a rectangle: strips of a few pixels that follow the border, all in the row above the map.
async function drawMap(page, map) {
  const file = path.resolve(source, map.source || '');
  if (!file.startsWith(source + path.sep) || !file.endsWith('.json') || !fs.existsSync(file))
    throw new Error(`${page}: data-rhea-shapes of ${map.id} must be a .json file inside the source folder`);
  const text = fs.readFileSync(file, 'utf8');
  const key = createHash('sha256').update(fs.readFileSync(fileURLToPath(import.meta.url))).update(text)
    .update(JSON.stringify({map, width, height, renderScale, dialogScale, namespace})).digest('hex').slice(0, 12);
  if (fs.existsSync(path.join(cacheRoot, 'maps', key, 'map.json'))) restoreMap(key);
  if (drawnMaps.has(key)) return {key, drawn: drawnMaps.get(key)};
  const shapes = JSON.parse(text);
  const ids = new Set();
  for (const shape of shapes.shapes) {
    if (!/^[a-z0-9_-]+$/.test(shape.id) || ids.has(shape.id) || !/^[MLHVCSQTAZmlhvcsqtaz0-9 .,-]+$/.test(shape.path) || shape.marker?.length !== 2)
      throw new Error(`${page}: invalid or duplicate area ${shape.id} in ${map.source}`);
    ids.add(shape.id);
  }
  const folder = path.join(cacheRoot, 'maps', key);
  const textures = path.join(folder, 'textures');
  fs.rmSync(folder, {recursive: true, force: true});
  fs.mkdirSync(textures, {recursive: true});

  // Same size and scale as the page itself, so that pixels of the areas and of the page line up.
  const canvas = await context.newPage();
  await canvas.setViewportSize({width: pageWidth, height: pageHeight});
  await canvas.setContent(`<style>html, body { margin: 0; background: transparent } svg { position: absolute; left: ${map.x}px; top: ${map.y}px }</style>
    <svg width="${map.width}" height="${map.height}" viewBox="0 0 ${shapes.width} ${shapes.height}" preserveAspectRatio="none">
      <defs><pattern id="stripes" width="7" height="7" patternUnits="userSpaceOnUse" patternTransform="rotate(45)"><rect width="2.6" height="7" fill="#fff"/></pattern>
        <mask id="inside"><path fill="#fff"/><path fill="none" stroke="#000" stroke-width="1.5"/></mask><clipPath id="clip"><path/></clipPath></defs>
      <g id="solid" class="layer"><path fill="#fff"/></g>
      <g id="fill" class="layer" mask="url(#inside)"><path fill="#fff" fill-opacity=".6"/></g>
      <g id="stripe" class="layer" mask="url(#inside)"><path fill="url(#stripes)" fill-opacity=".6"/></g>
      <g id="edge" class="layer" clip-path="url(#clip)"><path fill="none" stroke="#fff" stroke-width="4.4" stroke-linejoin="round"/></g></svg>`);
  const scaleX = map.width / shapes.width * dialogScale, scaleY = map.height / shapes.height * dialogScale;
  const left = map.x * dialogScale, top = map.y * dialogScale;
  const pieces = [];
  let codepoint = 0xE000;
  const row = Math.floor((Math.round(top) - 4) / rowHeight);
  if (row < 0) throw new Error(`${page}: map ${map.id} needs a glyph row above it`);
  const strip = 3;
  const strips = Math.ceil((Math.round(map.height * dialogScale)) / strip);
  const areas = [];
  for (const shape of shapes.shapes) {
    const bounds = await canvas.evaluate(d => {
      document.querySelectorAll('path').forEach(node => node.setAttribute('d', d));
      const box = document.querySelector('#solid path').getBBox();
      return {x: box.x, y: box.y, right: box.x + box.width, bottom: box.y + box.height};
    }, shape.path);
    const x0 = Math.max(0, Math.floor(left + bounds.x * scaleX) - 1), x1 = Math.min(width, Math.ceil(left + bounds.right * scaleX) + 1);
    const y0 = Math.floor((top + bounds.y * scaleY) / rowHeight), y1 = Math.min(height / rowHeight, Math.ceil((top + bounds.bottom * scaleY) / rowHeight));
    if (bounds.x < -.5 || bounds.y < -.5 || bounds.right > shapes.width + .5 || bounds.bottom > shapes.height + .5)
      throw new Error(`${page}: area ${shape.id} is outside its map`);
    const layers = {};
    for (const layer of ['solid', 'fill', 'stripe', 'edge']) {
      await canvas.evaluate(visible => document.querySelectorAll('.layer').forEach(node => { node.style.display = node.id === visible ? '' : 'none'; }), layer);
      layers[layer] = PNG.sync.read(await canvas.screenshot({omitBackground: true}));
    }
    const alpha = (png, x, y) => x < 0 || y < 0 || x >= png.width || y >= png.height ? 0 : png.data[(y * png.width + x) * 4 + 3];
    const tiles = [];
    for (let line = y0; line < y1; line++) for (let x = x0; x < x1; x += maxGlyphWidth) {
      const tile = {row: line, x, width: Math.min(maxGlyphWidth, x1 - x)};
      for (const layer of ['fill', 'stripe', 'edge']) {
        const piece = new PNG({width: tile.width * renderScale, height: rowHeight * renderScale});
        let painted = false;
        for (let py = 0; py < piece.height; py++) for (let px = 0; px < piece.width; px++) {
          const value = alpha(layers[layer], x * renderScale + px, line * rowHeight * renderScale + py);
          piece.data.fill(255, (py * piece.width + px) * 4, (py * piece.width + px) * 4 + 3);
          piece.data[(py * piece.width + px) * 4 + 3] = value;
          painted ||= value > 25;
        }
        if (!painted) continue;
        const guard = piece.width * 4 - 1;
        if (piece.data[guard] === 0) piece.data[guard] = 1;
        tile[layer] = String.fromCodePoint(codepoint);
        pieces.push({glyph: tile[layer], png: piece});
        if (++codepoint === 0xF000) throw new Error(`${page}: map ${map.id} has too many areas`);
      }
      if (tile.fill || tile.edge) tiles.push(tile);
    }

    // A run of strips goes down the area. It only ever moves left between two strips, since a gap would be clickable too.
    const runs = [];
    for (let index = 0; index < strips; index++) {
      const y = Math.floor((Math.round(top) + index * strip + strip / 2) * renderScale);
      for (let x = x0; x < x1; x++) {
        const inside = at => at < x1 && alpha(layers.solid, Math.floor((at + .5) * renderScale), y) > 127;
        if (!inside(x)) continue;
        const start = x;
        while (inside(x)) x++;
        runs.push({index, x: start, width: x - start});
      }
    }
    const hits = [];
    for (const run of runs) {
      let hit = hits.find(entry => entry.x + entry.width >= run.x);
      if (!hit) hits.push(hit = {x: run.x, width: 0, text: ''});
      else hit.text += backwards(hit.x + hit.width - run.x);
      for (let bit = 5, rest = run.width; bit >= 0; bit--) for (; rest >= 1 << bit; rest -= 1 << bit)
        hit.text += String.fromCodePoint(0xE000 + run.index * 6 + bit) + '\uF000';
      hit.width = run.x + run.width - hit.x;
    }
    if (!tiles.length || !hits.length) throw new Error(`${page}: area ${shape.id} is too small`);
    areas.push({id: shape.id, marker: [left + shape.marker[0] * scaleX, top + shape.marker[1] * scaleY], tiles, hits});
  }
  await canvas.close();

  // One image with an all but invisible glyph for each power of two, used at every height.
  const glyphs = new PNG({width: 6 * 32, height: strip});
  for (let bit = 0; bit < 6; bit++) glyphs.data[(bit * 32 + (1 << bit) - 1) * 4 + 3] = 1;
  fs.writeFileSync(path.join(textures, `map_${key}_hits.png`), PNG.sync.write(glyphs));
  const hitProviders = [{type: 'space', advances: BACKWARDS}];
  for (let index = 0; index < strips; index++) hitProviders.push({type: 'bitmap', file: `${namespace}:font/map_${key}_hits.png`,
    ascent: 7 - (Math.round(top) + index * strip - row * rowHeight), height: strip,
    chars: [String.fromCodePoint(...Array.from({length: 6}, (_, bit) => 0xE000 + index * 6 + bit))]});
  fs.writeFileSync(path.join(folder, 'font.json'), JSON.stringify({providers: writeSheets(pieces, textures, `map_${key}`)}));
  fs.writeFileSync(path.join(folder, 'hits.json'), JSON.stringify({providers: hitProviders}));
  fs.writeFileSync(path.join(folder, 'map.json'), JSON.stringify({row, areas}));
  restoreMap(key);
  return {key, drawn: drawnMaps.get(key)};
}

function restoreMap(key) {
  if (drawnMaps.has(key)) return;
  const folder = path.join(cacheRoot, 'maps', key);
  fs.cpSync(path.join(folder, 'textures'), textureDir, {recursive: true});
  fs.copyFileSync(path.join(folder, 'font.json'), path.join(fontDir, `map_${key}.json`));
  fs.copyFileSync(path.join(folder, 'hits.json'), path.join(fontDir, `map_${key}_hits.json`));
  drawnMaps.set(key, JSON.parse(fs.readFileSync(path.join(folder, 'map.json'), 'utf8')));
}

function backwards(pixels) {
  let result = '';
  for (const [glyph, advance] of Object.entries(BACKWARDS).sort((a, b) => a[1] - b[1]))
    for (; pixels >= -advance; pixels += advance) result += glyph;
  return result;
}

// Hover cards are item tooltips with their own frame: "plain" for text and "card" with a title band.
async function writeTooltip(icons) {
  const asset = (key, extension) => {
    const file = path.resolve(source, manifest.tooltip[key] || '');
    if (!file.startsWith(source + path.sep) || !file.toLowerCase().endsWith(extension) || !fs.existsSync(file))
      throw new Error(`tooltip.${key} must be a ${extension} file inside the source folder`);
    return file;
  };
  const runtimeDir = path.join(templateDir, 'fonts');
  fs.mkdirSync(runtimeDir, {recursive: true});
  for (const key of ['title', 'body']) {
    fs.copyFileSync(asset(key, '.ttf'), path.join(fontDir, `tip_${key}.ttf`));
    fs.copyFileSync(asset(key, '.ttf'), path.join(runtimeDir, `tip_${key}.ttf`));
    writeFont(`tip_${key}`, [{type: 'ttf', file: `${namespace}:tip_${key}.ttf`, shift: [0, 0], size: tooltipSize, oversample: bodyFontOversample}]);
  }
  const sprites = path.join(pack, 'assets', namespace, 'textures/gui/sprites/tooltip');
  fs.mkdirSync(sprites, {recursive: true});
  const empty = PNG.sync.write(new PNG({width: 100, height: 100}));
  for (const [key, border] of [['plain', 16], ['card', {left: 16, top: 24, right: 16, bottom: 16}]]) {
    const image = PNG.sync.read(fs.readFileSync(asset(key, '.png')));
    if (image.width !== image.height || image.width % 100 !== 0) throw new Error(`tooltip.${key} must be a square of 100 pixels or a multiple`);
    fs.copyFileSync(asset(key, '.png'), path.join(sprites, `rhea_${key}_background.png`));
    fs.writeFileSync(path.join(sprites, `rhea_${key}_frame.png`), empty);
    for (const [part, edge] of [['background', border], ['frame', 1]])
      fs.writeFileSync(path.join(sprites, `rhea_${key}_${part}.png.mcmeta`), JSON.stringify({gui: {scaling:
        {type: 'nine_slice', width: 100, height: 100, border: edge, stretch_inner: true}}}));
  }
  writeFillFont('tip_fill_4_p3');
  if (icons.size) await writeIconFont('tip_icons_11_m2', icons);
}

function pageKey(definition, htmlPath, markdownPath) {
  const digest = createHash('sha256');
  digest.update(fs.readFileSync(fileURLToPath(import.meta.url)));
  digest.update(JSON.stringify({definition, namespace, fontId, width, height, dialogScale, renderScale,
    bodyFontSize, bodyFontOversample, packVersion, icons: manifest.icons, tooltip: manifest.tooltip}));
  // A plugin project inside the UI folder is no part of the pages, and Gradle locks files in it while it runs.
  const unrelated = (dir, name) => name.startsWith('.') || name === 'node_modules' || dir === output || dir === cacheRoot ||
    ['build.gradle', 'build.gradle.kts'].some(file => fs.existsSync(path.join(dir, file)));
  const visit = dir => fs.readdirSync(dir, {withFileTypes: true}).flatMap(entry => {
    const file = path.join(dir, entry.name);
    if (entry.isDirectory()) return unrelated(file, entry.name) ? [] : visit(file);
    // Other pages' HTML and Markdown do not affect this page. Shared CSS,
    // fonts, and artwork do, and are included in the page fingerprint.
    if (file === path.join(source, 'rhea.json') ||
        (/\.(?:html?|md)$/i.test(file) && file !== htmlPath && file !== markdownPath)) return [];
    return [file];
  });
  for (const file of visit(source).sort()) {
    digest.update(path.relative(source, file));
    digest.update(fs.readFileSync(file));
  }
  if (markdownPath && !markdownPath.startsWith(source + path.sep)) digest.update(fs.readFileSync(markdownPath));
  return digest.digest('hex');
}

function selectedKeys(definition) {
  // Old pages used chapter for the same one-of-many choice.
  const value = definition.selected ?? definition.chapter;
  const keys = value == null ? [] : Array.isArray(value) ? value : [value];
  if (!keys.every(key => typeof key === 'string' && key.length > 0 && !/\s/.test(key)))
    throw new Error(`${definition.id}: selected must be a string or an array of non-empty keys without spaces`);
  return [...new Set(keys)];
}

// Convert edges together so adjacent controls cannot claim the same click row.
function compactGeometry(id, geometry) {
  const edge = x => Math.round(x * dialogScale);
  const row = y => Math.round(y * dialogScale / rowHeight) * rowHeight;
  for (const icon of geometry.icons) {
    icon.x = edge(icon.x);
    icon.y = edge(icon.y);
    icon.width = icon.height = edge(icon.height);
  }
  for (const box of [...geometry.slots, ...geometry.actions, ...geometry.visuals]) {
    box.width = edge(box.x + box.width) - edge(box.x);
    box.x = edge(box.x);
  }
  for (const slot of geometry.slots) {
    const lines = Math.floor(slot.height / slot.lineHeight);
    slot.baseline = (slot.y + slot.baseline) * dialogScale - Math.floor(slot.y * dialogScale);
    slot.y = Math.floor(slot.y * dialogScale);
    slot.fontSize *= dialogScale;
    slot.lineHeight = edge(slot.lineHeight);
    slot.height = lines * slot.lineHeight;
  }
  for (const action of geometry.actions) {
    // A narrow button straddling a boundary still owns the row containing its center.
    const top = row(action.y);
    const bottom = row(action.y + action.height);
    action.y = top === bottom ? Math.floor((action.y + action.height / 2) * dialogScale / rowHeight) * rowHeight : top;
    action.height = Math.max(rowHeight, bottom - top);
  }
  for (const visual of geometry.visuals) {
    if (visual.kind === 'horizontal') {
      const bottom = edge(visual.y + visual.height);
      visual.y = edge(visual.y);
      visual.height = Math.max(1, bottom - visual.y);
    } else {
      const bottom = Math.floor((visual.y + visual.height) * dialogScale / rowHeight) * rowHeight;
      visual.y = row(visual.y);
      visual.height = bottom - visual.y;
      if (visual.height < rowHeight || visual.kind === 'vertical' || visual.width < 8 * visual.points)
        throw new Error(id + ': unsupported compact visual ' + visual.id);
    }
  }
}

// Minecraft draws a font baseline seven pixels below the top of its nine-pixel row.
// Each line gets the row it ends in, because later rows paint over earlier ones, and
// a font variant that moves it back to the exact baseline. Aligned blocks depend on how
// many lines are shown, so they have one set of placements per line count.
function placeLines(slot) {
  const maxLines = Math.floor(slot.height / slot.lineHeight);
  const lastRow = height / rowHeight - 1;
  const descent = slot.fontSize * 0.25;
  const place = count => Array.from({length: count}, (_, line) => {
    const lift = slot.valign === 'middle' ? (count - 1) / 2 : slot.valign === 'bottom' ? count - 1 : 0;
    // Half pixels are exact in the sampled font at every supported oversample.
    const target = Math.round((slot.y + slot.baseline + (line - lift) * slot.lineHeight) * 2) / 2;
    const row = Math.min(lastRow, Math.max(0, Math.ceil((target + descent) / rowHeight) - 1));
    return {row, shift: target - row * rowHeight - 7};
  });
  return slot.valign === 'top' ? [place(maxLines)] : Array.from({length: maxLines}, (_, i) => place(i + 1));
}

// Half pixels become a "_5" suffix: resource names cannot contain a dot.
function shiftedFont(name, shift) {
  if (shift === 0) return name;
  return `${name}_shift_${shift > 0 ? 'p' : 'm'}${String(Math.abs(shift)).replace('.', '_')}`;
}

// Reject geometry that cannot map cleanly to the dialog's glyph rows.
function validateGeometry(id, geometry, width, height) {
  if (geometry.canvas.width !== width || geometry.canvas.height !== height) throw new Error(`${id}: canvas mismatch`);
  const entries = [...geometry.actions, ...geometry.slots, ...geometry.visuals, ...geometry.icons, ...geometry.maps];
  const ids = new Set();
  for (const item of entries) {
    if (geometry.slots.includes(item) && !['left', 'center', 'right'].includes(item.align))
      throw new Error(`${id}: unsupported slot alignment ${item.align}`);
    if (geometry.slots.includes(item) && !['top', 'middle', 'bottom'].includes(item.valign))
      throw new Error(`${id}: unsupported vertical slot alignment ${item.valign}`);
    if (geometry.slots.includes(item) && item.height < item.lineHeight)
      throw new Error(`${id}: slot ${item.id} is ${item.height}px tall but its line height is ${item.lineHeight}px`);
    if (!/^[a-z0-9:_-]+$/.test(item.id) || ids.has(item.id)) throw new Error(`${id}: invalid/duplicate target ${item.id}`);
    ids.add(item.id);
    if (item.width <= 0 || item.height <= 0)
      throw new Error(`${id}: target ${item.id} has no area`);
    if (item.x < 0 || item.y < 0 || item.x + item.width > width || item.y + item.height > height)
      throw new Error(`${id}: target ${item.id} is clipped`);
    if (geometry.visuals.includes(item)) {
      const valid = item.kind === 'horizontal' ? item.height <= rowHeight :
        item.kind === 'vertical' ? item.width === 6 && item.height % 9 === 0 :
        item.kind === 'bars' && Number.isInteger(item.points) && item.points >= 1 &&
          item.points <= 30 && Math.floor(item.width / item.points) >= 8 && item.height % 9 === 0;
      if (!valid || (item.kind !== 'horizontal' && item.y % 9 !== 0)) throw new Error(`${id}: visual ${item.id} has unsupported dimensions ${JSON.stringify(item)}`);
    }
  }
  for (const icon of geometry.icons)
    if (icon.width !== icon.height || icon.width * dialogScale < 6 || icon.width * dialogScale > 48)
      throw new Error(`${id}: icon ${icon.id} must be a square of 6 to 48 dialog pixels`);
  for (let i = 0; i < entries.length; i++) for (let j = i + 1; j < entries.length; j++) {
    const a = entries[i], b = entries[j];
    if (a.x < b.x + b.width && a.x + a.width > b.x && a.y < b.y + b.height && a.y + a.height > b.y) {
      const action = geometry.actions.includes(a) ? a : geometry.actions.includes(b) ? b : null;
      const slot = action === a ? b : a;
      if (action && !geometry.actions.includes(slot) && !geometry.maps.includes(slot) && slot.x >= action.x && slot.y >= action.y &&
          slot.x + slot.width <= action.x + action.width &&
          slot.y + slot.height <= action.y + action.height) {
        slot.action = action.id;
        continue;
      }
      throw new Error(`${id}: overlapping targets ${a.id} ${JSON.stringify(a)} and ${b.id} ${JSON.stringify(b)}`);
    }
  }
}
