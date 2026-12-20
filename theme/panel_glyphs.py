"""Paints the ink panels that float in the world as font glyphs, for text displays.

Usage: python panel_glyphs.py [panel ...]      panels: factions-building
Writes the tiles to <folder>/textures/font and the fonts <prefix>, <prefix>_title and <prefix>_small
to <folder>/font. The title and small fonts only hold text; the panel font holds the tiles,
icons, spaces and the body text.
Needs Pillow and numpy. Every result is seeded, so running it again gives the same files.

A text display can only draw text, so the panel is cut into tiles. Every text line of the
display starts with one row of tiles, steps back with negative spaces and then draws its text
on top. A display stacks its lines ten pixels apart, which is the height of a row of tiles.

Code points, all in the panel's own font:
  U+E000 + c            top row, column c (0-15)
  U+E010 + 16 * r + c   body row r (0-7), column c; rows repeat for taller panels
  U+E090 + c            bottom row, column c; four pixels taller than the others
  U+E100 / E101 / E102  check, cross and bullet icons, white so the text colour tints them
  U+E110                meter cell, three pixels wide, white
  U+E120                ornament for the top row, white
  U+E200 - E20A         negative spaces of 256, 128 ... 1, 0.5 and 0.25 pixels
  U+E210 - E219         positive spaces of 0.25, 0.5, 1 ... 128 pixels

Column 0 holds the left edge and column 15 the right edge, columns 1-14 the ink between them.
A panel of n columns uses columns 0, 1 ... n-2 and 15. Bitmap glyphs advance one pixel more
than they are wide, so the code that writes them follows every tile with a -1 space.
"""
import json
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

import paint
from paint import swash, PANEL_SET

HERE = Path(__file__).parent
SOURCES = HERE.parent.parent
SCALE = 4
COLUMNS, TILE, ROW, BODY_ROWS, BOTTOM = 16, 16, 10, 8, 14
SPACES = [-256, -128, -64, -32, -16, -8, -4, -2, -1, -.5, -.25]
POSITIVE = [.25, .5, 1, 2, 4, 8, 16, 32, 64, 128]


def sheet(seed):
    """One stroke of ink as wide as the widest panel, with a top row, the body rows and a bottom row."""
    paint.SCALE = SCALE
    height = ROW + BODY_ROWS * ROW + BOTTOM
    image = swash(COLUMNS * TILE, height, **{**PANEL_SET, 'ends': (4, 5)}, seed=seed)
    data = np.asarray(image).copy()
    # Ink should hide the world behind the text: keep the dry gaps, but only as faint streaks.
    alpha = data[..., 3].astype(np.float32) / 255
    inner = np.zeros_like(alpha)
    margin = 6 * SCALE
    inner[margin:-margin, margin:-margin] = 1
    data[..., 3] = (np.maximum(alpha, inner * (.82 + .18 * alpha)) * 255 + .5).astype(np.uint8)
    return data


def tiles(data, top, height):
    """The sixteen tiles of one row. Every tile keeps its full width, so each glyph advances the same."""
    row = data[top * SCALE:(top + height) * SCALE].copy()
    for column in range(COLUMNS):
        right = (column + 1) * TILE * SCALE - 1
        if not row[:, right, 3].any():
            row[0, right, 3] = 1
    return Image.fromarray(row, 'RGBA')


def supersampled(width, height, draw):
    """Draws white shapes four times larger and scales them down for smooth edges."""
    big = Image.new('L', (width * 4, height * 4), 0)
    draw(ImageDraw.Draw(big), 4)
    mask = big.resize((width, height), Image.LANCZOS)
    image = Image.new('RGBA', (width, height), (255, 255, 255, 0))
    image.putalpha(mask)
    return image


def icons():
    size = 8 * SCALE

    def check(d, k):
        s = size * k
        d.line([(s * .14, s * .52), (s * .40, s * .78), (s * .88, s * .2)], fill=255, width=int(s * .16), joint='curve')

    def cross(d, k):
        s = size * k
        d.line([(s * .2, s * .2), (s * .8, s * .8)], fill=255, width=int(s * .15))
        d.line([(s * .8, s * .2), (s * .2, s * .8)], fill=255, width=int(s * .15))

    def bullet(d, k):
        s = size * k
        d.polygon([(s * .5, s * .3), (s * .7, s * .5), (s * .5, s * .7), (s * .3, s * .5)], fill=255)

    strip = Image.new('RGBA', (size * 3, size), (255, 255, 255, 0))
    for index, draw in enumerate((check, cross, bullet)):
        strip.paste(supersampled(size, size, draw), (index * size, 0))
        # A faint pixel in the last column gives every icon the same advance, so rows line up.
        strip.putpixel(((index + 1) * size - 1, 0), (255, 255, 255, 1))
    return strip


def meter_cell():
    return Image.new('RGBA', (3 * SCALE, 4 * SCALE), (255, 255, 255, 255))


def ornament():
    width, height = 56 * SCALE, 5 * SCALE

    def draw(d, k):
        w, h = width * k, height * k
        middle = h / 2
        for side in (-1, 1):
            # A rule that thins out towards its ends, broken around the diamond.
            steps = 60
            for i in range(steps):
                t0, t1 = i / steps, (i + 1) / steps
                x0 = w / 2 + side * (w * .09 + t0 * w * .41)
                x1 = w / 2 + side * (w * .09 + t1 * w * .41)
                thickness = max(k, (1 - t0) ** 1.4 * h * .26)
                d.rectangle([min(x0, x1), middle - thickness / 2, max(x0, x1), middle + thickness / 2], fill=255)
        r = h * .42
        d.polygon([(w / 2, middle - r), (w / 2 + r, middle), (w / 2, middle + r), (w / 2 - r, middle)], fill=255)

    image = supersampled(width, height, draw)
    # The glyph advances by its widest painted column, so the tapered ends must not vanish.
    for x in (0, width - 1):
        if not image.getpixel((x, height // 2))[3]:
            image.putpixel((x, height // 2), (255, 255, 255, 1))
    return image


def codes(start, count):
    return ''.join(chr(start + i) for i in range(count))


def font(prefix, body_font):
    bitmap = lambda name, height, ascent, chars: {
        'type': 'bitmap', 'file': f'factions:font/{prefix}_{name}.png', 'height': height, 'ascent': ascent, 'chars': chars}
    providers = [
        bitmap('top', ROW, 7, [codes(0xE000, COLUMNS)]),
        bitmap('body', ROW, 7, [codes(0xE010 + COLUMNS * r, COLUMNS) for r in range(BODY_ROWS)]),
        bitmap('bottom', BOTTOM, 7, [codes(0xE090, COLUMNS)]),
        bitmap('icons', 8, 6, [codes(0xE100, 3)]),
        bitmap('meter', 4, 4, [chr(0xE110)]),
        bitmap('ornament', 5, 4, [chr(0xE120)]),
        {'type': 'space', 'advances': {**{chr(0xE200 + i): v for i, v in enumerate(SPACES)},
                                       **{chr(0xE210 + i): v for i, v in enumerate(POSITIVE)}}},
        body_font,
    ]
    return {'providers': providers}


PANELS = {
    'factions-building': dict(folder='Factions/src/main/pack/assets/factions', prefix='building_panel', seed=91,
                              body={'type': 'ttf', 'file': 'factions_ui:body.ttf', 'shift': [0, .5], 'size': 10, 'oversample': 4},
                              title={'type': 'ttf', 'file': 'factions:panel_title.ttf', 'shift': [0, 1.5], 'size': 12, 'oversample': 4},
                              small={'type': 'ttf', 'file': 'factions_ui:body.ttf', 'shift': [0, 1], 'size': 8, 'oversample': 4}),
}


if __name__ == '__main__':
    for name in sys.argv[1:] or PANELS:
        panel = PANELS[name]
        root = SOURCES / panel['folder']
        textures = root / 'textures' / 'font'
        textures.mkdir(parents=True, exist_ok=True)
        prefix = panel['prefix']
        data = sheet(panel['seed'])
        images = {
            'top': tiles(data, 0, ROW),
            'body': Image.fromarray(np.concatenate([np.asarray(tiles(data, ROW * (1 + r), ROW)) for r in range(BODY_ROWS)]), 'RGBA'),
            'bottom': tiles(data, ROW * (1 + BODY_ROWS), BOTTOM),
            'icons': icons(),
            'meter': meter_cell(),
            'ornament': ornament(),
        }
        for part, image in images.items():
            image.save(textures / f'{prefix}_{part}.png', optimize=True)
            print(name, part, image.size)
        fonts = root / 'font'
        fonts.mkdir(parents=True, exist_ok=True)
        (fonts / f'{prefix}.json').write_text(json.dumps(font(prefix, panel['body']), indent=2, ensure_ascii=True) + '\n')
        for variant in ('title', 'small'):
            (fonts / f'{prefix}_{variant}.json').write_text(json.dumps({'providers': [panel[variant]]}, indent=2) + '\n')
