import fs from 'node:fs';
import path from 'node:path';
import {PNG} from 'pngjs';

// Load the compiler output and its bitmap font.
const output = path.resolve(process.argv[2] || 'build/rhea');
const readJson = file => JSON.parse(fs.readFileSync(file, 'utf8'));
const {namespace, renderScale = 1, packVersion, pages} = readJson(path.join(output, 'manifest.json'));
const expected = Number(process.argv[3] || 0);
if (!pages.length || (expected && pages.length !== expected)) throw new Error(`Unexpected page count: ${pages.length}`);

// Check page targets, live fonts, and the width of each glyph row.
const artFonts = new Map();
for (const id of pages) {
  const page = readJson(path.join(output, 'templates', `${id}.json`));
  const fontName = page.font.split(':')[1];
  const font = readJson(path.join(output, 'pack/assets', namespace, `font/${fontName}.json`));
  const spacing = font.providers.find(p => p.type === 'space')?.advances;
  if (!spacing || spacing['\uF014'] !== -0.5 || spacing['\uF015'] !== 0.5 ||
      spacing['\uF016'] !== -0.25 || spacing['\uF017'] !== 0.25)
    throw new Error(`${id}: fractional spacing glyphs are missing`);
  const glyphs = artGlyphs(fontName, font);
  if (page.rows.length * 9 !== page.height) throw new Error(`${id}: row count mismatch`);
  if (new Set(page.actions).size !== page.actions.length || new Set(page.slots.map(s => s.id)).size !== page.slots.length)
    throw new Error(`${id}: duplicate targets`);

  for (const slot of page.slots) {
    if (slot.action && !page.actions.includes(slot.action))
      throw new Error(`${id}: slot ${slot.id} references unknown action ${slot.action}`);
    if (slot.font) {
      const font = readJson(path.join(output, 'pack/assets', namespace, `font/${slot.font}.json`));
      if (font.providers[0]?.size !== slot.fontSize || font.providers[0]?.oversample !== slot.fontOversample)
        throw new Error(`${id}: slot ${slot.id} has no matching font`);
      if (!fs.existsSync(path.join(output, 'templates/fonts', slot.fontFile)))
        throw new Error(`${id}: slot ${slot.id} has no runtime font`);
    }
    for (const line of slot.placements.flat()) {
      if (line.row < 0 || line.row >= page.rows.length) throw new Error(`${id}: slot ${slot.id} is outside the page`);
      const placed = readJson(path.join(output, 'pack/assets', namespace, `font/${line.font}.json`)).providers[0];
      const suffix = line.font.match(/_shift_([pm])(\d+(?:_5)?)$/);
      const shift = suffix ? Number(suffix[2].replace('_', '.')) * (suffix[1] === 'p' ? 1 : -1) : 0;
      if (placed?.shift?.[1] !== shift) throw new Error(`${id}: slot ${slot.id} has no matching shifted font`);
    }
  }

  for (const item of [...page.icons, ...page.visuals.filter(visual => visual.kind === 'horizontal')]) {
    if (item.row < 0 || item.row >= page.rows.length) throw new Error(`${id}: ${item.id} is outside the page`);
    if (item.action && !page.actions.includes(item.action)) throw new Error(`${id}: ${item.id} references unknown action ${item.action}`);
    const [provider] = readJson(path.join(output, 'pack/assets', namespace, `font/${item.font}.json`)).providers;
    if (provider.ascent > provider.height) throw new Error(`${id}: ${item.id} has an ascent above its height`);
    if (!fs.existsSync(path.join(output, 'pack/assets', namespace, 'textures', provider.file.split(':')[1])))
      throw new Error(`${id}: ${item.id} has no texture`);
  }

  const areas = new Set();
  for (const map of page.maps) {
    const chars = [map.font, map.hitFont].map(name => new Set(readJson(path.join(output, 'pack/assets', namespace, `font/${name}.json`)).providers
      .flatMap(provider => {
        if (provider.type === 'space') return Object.keys(provider.advances);
        if (provider.ascent > provider.height) throw new Error(`${id}: map ${map.id} has an ascent above its height`);
        if (!fs.existsSync(path.join(output, 'pack/assets', namespace, 'textures', provider.file.split(':')[1])))
          throw new Error(`${id}: map ${map.id} has no texture`);
        return [...provider.chars.join('')];
      })));
    for (const area of map.areas) {
      areas.add(`${map.id}:${area.id}`);
      if (!area.tiles.length || !area.hits.length) throw new Error(`${id}: area ${area.id} is empty`);
      for (const tile of area.tiles) {
        if (tile.row < 0 || tile.row >= page.rows.length || tile.x < 0 || tile.x + tile.width > page.width) throw new Error(`${id}: area ${area.id} is outside the page`);
        for (const glyph of [tile.fill, tile.stripe, tile.edge]) if (glyph && !chars[0].has(glyph)) throw new Error(`${id}: area ${area.id} has a missing glyph`);
      }
      for (const hit of area.hits) if ([...hit.text].some(glyph => !chars[1].has(glyph))) throw new Error(`${id}: area ${area.id} has a missing click glyph`);
    }
  }

  for (const [type, ids] of [['action', page.actions], ['slot', page.slots.map(s => s.id)]]) {
    const outlined = new Set(page.outline.filter(item => item.type === type || (type === 'action' && item.type === 'area')).map(item => item.id));
    for (const target of ids) if (!outlined.has(target)) throw new Error(`${id}: ${type} ${target} is missing in the outline`);
  }

  const clickable = new Set([...page.rows.flat().map(item => item.action), ...areas]);
  for (const action of page.actions) {
    if (!clickable.has(action)) throw new Error(`${id}: action ${action} has no clickable glyph row`);
  }
  for (const row of page.rows) {
    const total = row.reduce((sum, item) => {
      if (!glyphs.has(item.glyph)) throw new Error(`${id}: missing glyph`);
      if (item.action && !page.actions.includes(item.action)) throw new Error(`${id}: unknown action`);
      return sum + glyphs.get(item.glyph);
    }, 0);
    if (total !== page.width) throw new Error(`${id}: row width ${total} differs from ${page.width}`);
  }
}

// The standalone pack must declare the same version as the manifest.
const pack = readJson(path.join(output, 'pack.mcmeta'));
if (JSON.stringify(pack.pack.min_format) !== JSON.stringify(packVersion) ||
    JSON.stringify(pack.pack.max_format) !== JSON.stringify(packVersion))
  throw new Error('Pack format does not match the manifest');
const glyphCount = [...artFonts.values()].reduce((sum, glyphs) => sum + glyphs.size, 0);
console.log(`Verified ${pages.length} pages and ${glyphCount} glyphs`);

// Widths of the glyphs on the sheets of a font, measured the way Minecraft does it.
function artGlyphs(name, font) {
  if (artFonts.has(name)) return artFonts.get(name);
  const glyphs = new Map();
  for (const provider of font.providers.filter(p => p.type === 'bitmap')) {
    const filename = path.join(output, 'pack/assets', namespace, 'textures', provider.file.split(':')[1]);
    const png = PNG.sync.read(fs.readFileSync(filename));
    const rows = provider.chars.map(row => [...row]);
    // Soft artwork has fewer pixels per dialog pixel, so its cells are lower than 9 × renderScale.
    const cell = png.width / rows[0].length, cellHeight = png.height / rows.length, scale = cellHeight / 9;
    if (rows.some(row => row.length !== rows[0].length) || !Number.isInteger(scale) || renderScale % scale !== 0 || cell > 240 || cell % scale !== 0)
      throw new Error(`Invalid glyph sheet ${filename}: ${png.width}×${png.height}`);
    for (const [y, row] of rows.entries()) for (const [x, char] of row.entries()) {
      if (char === '\0') continue;
      if (glyphs.has(char)) throw new Error(`${name}: duplicate glyph ${char}`);
      const right = (x + 1) * cell - 1;
      if (!Array.from({length: cellHeight}, (_, line) => png.data[((y * cellHeight + line) * png.width + right) * 4 + 3]).some(alpha => alpha > 0))
        throw new Error(`${filename}: Minecraft would trim the empty right edge`);
      glyphs.set(char, cell / scale);
    }
  }
  artFonts.set(name, glyphs);
  return glyphs;
}
