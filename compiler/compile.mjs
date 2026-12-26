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
const iconColumns = 8;
const iconPixels = 96;

// The atlas has a 256px glyph limit. Keep a little room and convert that
// limit back into dialog pixels before slicing the screenshot.
const maxGlyphWidth = Math.floor(240 / renderScale);
if (!/^[a-z0-9_.-]+$/.test(namespace) || !/^[a-z0-9_.-]+$/.test(fontId) ||
    !Number.isInteger(renderScale) || renderScale < 1 || renderScale > 6 ||
    !Number.isInteger(bodyFontSize) || bodyFontSize < 12 || bodyFontSize > 24 ||
    ![2, 4].includes(bodyFontOversample) ||
    !Array.isArray(packVersion) || packVersion.length !== 2 ||
    !packVersion.every(value => Number.isInteger(value) && value >= 0)) {
  throw new Error('Invalid namespace, font size, or renderScale');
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
const artworkDir = path.join(textureDir, 'art');
const fontDir = path.join(pack, 'assets', namespace, 'font');
const templateDir = path.join(output, 'templates');
const previewDir = path.join(output, 'previews');
for (const dir of [artworkDir, fontDir, templateDir, previewDir]) fs.mkdirSync(dir, {recursive: true});

// Texture glyphs are placed in the Private Use Area. Stable page order gives stable IDs.
const pageProviders = new Map();
const pageIds = new Set();
const fontShifts = new Set();
const slotFonts = new Map();
// Fonts for meters and icons, one per size and position inside a glyph row.
const fillFonts = new Set();
const iconFonts = new Set();
const cacheRoot = `${output}-cache`;
const freshPages = new Map();

// Render each page with the same local-asset policy.
const browser = await chromium.launch({headless: true});
try {
  const context = await browser.newContext({viewport: {width: manifest.width, height: manifest.height}, deviceScaleFactor: renderScale * dialogScale});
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
  const icons = await renderIcons(context);

  for (const definition of manifest.pages) {
    // Each page gets its own font so large projects can reuse the glyph range.
    let nextCodepoint = 0xE000;
    const providers = [];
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
        for (const name of ['template.json', 'preview.png', 'font.json']) {
          if (!fs.existsSync(path.join(cached, name))) throw new Error(`${id}: incomplete cached page`);
        }
        fs.copyFileSync(path.join(cached, 'template.json'), path.join(templateDir, `${id}.json`));
        fs.copyFileSync(path.join(cached, 'preview.png'), path.join(previewDir, `${id}.png`));
        fs.copyFileSync(path.join(cached, 'font.json'), path.join(fontDir, `${fontId}_${id}.json`));
        fs.cpSync(path.join(cached, 'textures'), artworkDir, {recursive: true});
        for (const entry of meta.slotFonts) slotFonts.set(entry.key, {source: entry.source, size: entry.size});
        for (const shift of meta.fontShifts) fontShifts.add(shift);
        for (const name of meta.fillFonts) fillFonts.add(name);
        for (const name of meta.iconFonts) iconFonts.add(name);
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
        const probe = document.createElement('span');
        const marker = document.createElement('i');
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
      for (const node of canvas.querySelectorAll('[data-rhea-action], [data-rhea-slot], [data-label], [data-rhea-meter], [data-rhea-bars]')) {
        if (!node.getClientRects().length) continue;
        const group = groups.indexOf(node.closest('[data-rhea-group]'));
        const add = (type, id, text) => outline.push({type, id, text,
          action: node.closest('[data-rhea-action]')?.getAttribute('data-rhea-action'),
          group: group < 0 ? undefined : group, nav: node.closest('nav, aside') ? true : undefined});
        if (node.hasAttribute('data-rhea-action'))
          add('action', node.getAttribute('data-rhea-action'), node.getAttribute('data-rhea-alt') || undefined);
        if (node.hasAttribute('data-rhea-slot')) add('slot', node.getAttribute('data-rhea-slot'));
        else if (node.hasAttribute('data-label')) add('label', undefined, node.textContent.trim());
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
          if (nextCodepoint === 0xF000) nextCodepoint = 0xF018; // spacing glyphs use F000–F017
          const codepoint = nextCodepoint++;
          if (codepoint >= 0xF800) throw new Error('Too many glyphs for the reserved Private Use Area');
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
          // Seven-pixel ascent puts the nine-pixel strip on the dialog text baseline.
          providers.push({type: 'bitmap', file: `${namespace}:font/art/${filename}`, ascent: 7, height: rowHeight,
            chars: [String.fromCodePoint(codepoint)]});
          segments.push({glyph: String.fromCodePoint(codepoint), action: action?.id || null});
        }
      }
      rows.push(segments);
    }

    fs.writeFileSync(path.join(templateDir, `${id}.json`), JSON.stringify({
      id, namespace, font: `${namespace}:${fontId}_${id}`, width, height, rows, slots: geometry.slots,
      visuals: geometry.visuals, icons: geometry.icons, glyphs: Object.fromEntries(icons),
      tooltip: manifest.tooltip ? {size: tooltipSize, oversample: bodyFontOversample} : undefined,
      actions: geometry.actions.map(a => a.id), outline: geometry.outline
    }));
    pageProviders.set(id, providers);
    freshPages.set(id, {key: cacheKey, slotKeys: pageSlotKeys, shifts: pageShifts, textures: pageTextures,
      fillFonts: pageFillFonts, iconFonts: pageIconFonts});
    console.log(`Compiled ${id}: ${rows.length} rows, ${geometry.actions.length} actions`);
  }

  // Shared bitmap font and spacing providers
  // The bitmap font adds one pixel of advance after each segment.
  // Space-provider advances undo the one-pixel bitmap padding and place live text.
  const spacing = {'\uF000': -1, '\uF001': -512, '\uF002': -256,
    '\uF003': -128, '\uF004': -64, '\uF005': -32, '\uF006': -16,
    '\uF007': -8, '\uF008': -4, '\uF009': -2, '\uF00A': 1,
    '\uF00B': 2, '\uF00C': 4, '\uF00D': 8, '\uF00E': 16,
    '\uF00F': 32, '\uF010': 64, '\uF011': 128, '\uF012': 256,
    '\uF013': 512, '\uF014': -0.5, '\uF015': 0.5,
    '\uF016': -0.25, '\uF017': 0.25};
  // Reusable white shapes for vertical meters and bars are tinted by the runtime. Their fixed
  // codepoints live above the ordinary page glyphs, so page edits cannot move them.
  const shapeProviders = [];
  const shape = (codepoint, logicalWidth, filledHeight, bottom = rowHeight) => {
    const png = new PNG({width: logicalWidth * renderScale, height: rowHeight * renderScale});
    for (let y = (bottom - filledHeight) * renderScale; y < bottom * renderScale; y++) {
      for (let x = 0; x < png.width; x++) {
        const offset = (y * png.width + x) * 4;
        png.data.fill(255, offset, offset + 4);
      }
    }
    const filename = `v_${codepoint.toString(16)}.png`;
    fs.writeFileSync(path.join(textureDir, filename), PNG.sync.write(png));
    shapeProviders.push({type: 'bitmap', file: `${namespace}:font/${filename}`, ascent: 7, height: rowHeight,
      chars: [String.fromCodePoint(codepoint)]});
  };
  for (let filled = 1; filled <= 9; filled++) {
    shape(0xF80F + filled, 6, filled);
    shape(0xF81F + filled, 4, filled);
  }
  for (const [id, providers] of pageProviders) {
    fs.writeFileSync(path.join(fontDir, `${fontId}_${id}.json`), JSON.stringify({
      providers: [{type: 'space', advances: spacing}, ...providers, ...shapeProviders]
    }));
  }
  for (const [id, meta] of freshPages) {
    const cached = path.join(cacheRoot, id);
    fs.rmSync(cached, {recursive: true, force: true});
    fs.mkdirSync(cached, {recursive: true});
    fs.copyFileSync(path.join(templateDir, `${id}.json`), path.join(cached, 'template.json'));
    fs.copyFileSync(path.join(previewDir, `${id}.png`), path.join(cached, 'preview.png'));
    fs.copyFileSync(path.join(fontDir, `${fontId}_${id}.json`), path.join(cached, 'font.json'));
    fs.mkdirSync(path.join(cached, 'textures'));
    for (const name of meta.textures) fs.copyFileSync(path.join(artworkDir, name), path.join(cached, 'textures', name));
    fs.writeFileSync(path.join(cached, 'meta.json'), JSON.stringify({key: meta.key,
      slotFonts: [...meta.slotKeys].map(key => ({key, ...slotFonts.get(key)})), fontShifts: [...meta.shifts],
      fillFonts: [...meta.fillFonts], iconFonts: [...meta.iconFonts]}));
  }

  if (manifest.tooltip) writeTooltip(icons);
  for (const name of fillFonts) writeFillFont(name);
  for (const name of iconFonts) writeIconFont(name, icons);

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

// White bars of 1, 2, 4 ... 32 pixels. Their image also covers the row above, so a bar can cross two rows.
function writeFillFont(name) {
  const {size, offset} = placement(name);
  writeFont(name, [1, 2, 4, 8, 16, 32].map((width, index) => {
    const png = new PNG({width, height: 2 * rowHeight});
    png.data.fill(255, (rowHeight + offset) * width * 4, (rowHeight + offset + size) * width * 4);
    const filename = `${name}_${width}.png`;
    fs.writeFileSync(path.join(textureDir, filename), PNG.sync.write(png));
    return {type: 'bitmap', file: `${namespace}:font/${filename}`, ascent: 7 + rowHeight, height: 2 * rowHeight,
      chars: [String.fromCodePoint(0xF800 + index)]};
  }));
}

// All icons share one sheet. Cells are twice as tall as the icon, which leaves room for its position.
async function renderIcons(context) {
  const glyphs = new Map();
  if (!manifest.icons) return glyphs;
  const folder = path.resolve(source, manifest.icons);
  if (!folder.startsWith(source + path.sep)) throw new Error('The icons folder must be inside the source folder');
  const files = fs.readdirSync(folder).filter(file => /\.(svg|png)$/i.test(file)).sort();
  if (!files.length) throw new Error('The icons folder has no SVG or PNG files');
  const sheet = new PNG({width: iconColumns * iconPixels, height: Math.ceil(files.length / iconColumns) * iconPixels * 2});
  const page = await context.newPage();
  await page.setViewportSize({width: 100, height: 100});
  await page.goto(pathToFileURL(path.resolve(source, manifest.pages[0].html || manifest.html || 'index.html')).href);
  for (const [index, file] of files.entries()) {
    const name = file.replace(/\.\w+$/, '');
    if (!/^[a-z0-9_]+$/.test(name) || glyphs.has(name)) throw new Error(`Invalid or duplicate icon name: ${file}`);
    const size = iconPixels / (renderScale * dialogScale);
    await page.evaluate(async ({url, size}) => {
      const image = new Image();
      image.src = url;
      image.style.cssText = `position:fixed;left:0;top:0;width:${size}px;height:${size}px;object-fit:contain`;
      document.body.replaceChildren(image);
      document.documentElement.style.background = document.body.style.background = 'transparent';
      await image.decode();
    }, {url: pathToFileURL(path.join(folder, file)).href, size});
    const icon = PNG.sync.read(await page.screenshot({omitBackground: true, clip: {x: 0, y: 0, width: size, height: size}}));
    if (icon.width !== iconPixels || icon.height !== iconPixels) throw new Error(`${file}: unexpected size ${icon.width}x${icon.height}`);
    const left = index % iconColumns * iconPixels, top = Math.floor(index / iconColumns) * iconPixels * 2;
    PNG.bitblt(icon, sheet, 0, 0, iconPixels, iconPixels, left, top);
    // Minecraft trims empty columns, so an invisible pixel keeps every icon equally wide.
    const guard = (top * sheet.width + left + iconPixels - 1) * 4 + 3;
    if (sheet.data[guard] === 0) sheet.data[guard] = 1;
    glyphs.set(name, String.fromCodePoint(0xE000 + index));
  }
  await page.close();
  fs.writeFileSync(path.join(textureDir, 'icons.png'), PNG.sync.write(sheet, {deflateLevel: 9}));
  return glyphs;
}

function writeIconFont(name, icons, ascent = 7 - placement(name).offset) {
  const {size} = placement(name);
  const chars = [...icons.values()];
  const rows = [];
  for (let i = 0; i < chars.length; i += iconColumns) rows.push(chars.slice(i, i + iconColumns).join('').padEnd(iconColumns, '\0'));
  writeFont(name, [{type: 'bitmap', file: `${namespace}:font/icons.png`, ascent, height: size * 2, chars: rows}]);
}

// Hover cards are item tooltips with their own frame: "plain" for text and "card" with a title band.
function writeTooltip(icons) {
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
  if (icons.size) writeIconFont('tip_icons_11_m2', icons);
}

function pageKey(definition, htmlPath, markdownPath) {
  const digest = createHash('sha256');
  digest.update(fs.readFileSync(fileURLToPath(import.meta.url)));
  digest.update(JSON.stringify({definition, namespace, fontId, width, height, dialogScale, renderScale,
    bodyFontSize, bodyFontOversample, packVersion, icons: manifest.icons, tooltip: manifest.tooltip}));
  const visit = dir => fs.readdirSync(dir, {withFileTypes: true}).flatMap(entry => {
    const file = path.join(dir, entry.name);
    if (entry.isDirectory()) return visit(file);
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
  const entries = [...geometry.actions, ...geometry.slots, ...geometry.visuals, ...geometry.icons];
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
      if (action && !geometry.actions.includes(slot) && slot.x >= action.x && slot.y >= action.y &&
          slot.x + slot.width <= action.x + action.width &&
          slot.y + slot.height <= action.y + action.height) {
        slot.action = action.id;
        continue;
      }
      throw new Error(`${id}: overlapping targets ${a.id} ${JSON.stringify(a)} and ${b.id} ${JSON.stringify(b)}`);
    }
  }
}
