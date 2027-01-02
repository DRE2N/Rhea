"""Paints the backdrops and brush strokes of the Erethon menus.

Usage: python paint.py [menu[:image] ...]      for example: python paint.py factions athena:back
Menus: aergia ariadne athena atlas hecate factions hephaestus questsxl
Needs Pillow and numpy. Every result is seeded, so running it again gives the same files.
"""
import sys
from pathlib import Path
from brush import *

HERE = Path(__file__).parent
SOURCES = HERE.parent.parent
SCALE = 3
INK = np.array([13, 18, 20], np.float32) / 255
RED, RED_UNDER = (166, 22, 24), (74, 10, 14)
GREEN, GREEN_UNDER = (46, 122, 58), (16, 52, 26)
SLATE, SLATE_UNDER = (39, 48, 52), (22, 28, 31)
STEEL, STEEL_UNDER = (62, 75, 80), (27, 34, 37)
PANEL = (23, 30, 33)


def backdrop(width, height, art, crop, reach, seed, fade=(.18, .5), lift=1.0):
    """Torn sheet of dark ink with a painted landscape across its top. reach is the painted height in GUI pixels."""
    w, h = width * SCALE, height * SCALE
    rng = np.random.default_rng(seed)
    sheet, grain = np.zeros((h, w), np.float32), np.zeros((h, w), np.float32)
    y = 0
    while y < h:
        band = int(rng.uniform(52, 84) * SCALE)
        top = min(y, max(0, h - band))
        mask = stroke(rng, w, band, 5.5, .2, (rng.uniform(3, 11) / width, rng.uniform(5, 14) / width), .05)
        ridge = (noise(rng, band, w, 4, w * .7) - .5) * mask
        sheet[top:top + band] = np.maximum(sheet[top:top + band], mask)
        grain[top:top + band] = grain[top:top + band] * (1 - mask) + ridge
        y += int(band * .55)
    inset = int(9 * SCALE)
    sheet[inset // 2:-inset // 2, inset:-inset] = 1
    ink = INK + grain[..., None] * .028

    area = reach * SCALE
    picture = Image.open(HERE / 'source' / art).convert('RGB')
    iw, ih = picture.size
    picture = picture.crop((int(crop[0] * iw), int(crop[1] * ih), int(crop[2] * iw), int(crop[3] * ih))).resize((w, area), Image.LANCZOS)
    picture = grade(picture, 1.25, .09, lift)
    # Strokes may run past the painted area, so its lower edge stays ragged.
    spill = min(h, area + 40 * SCALE)
    extended = Image.new('RGB', (w, spill))
    extended.paste(picture.crop((0, area - 1, w, area)).resize((w, spill)), (0, 0))
    extended.paste(picture, (0, 0))
    yy, xx = np.mgrid[0:spill, 0:w].astype(np.float32)
    ragged = noise(rng, spill, w, 30, 260) * .3 - .15
    weight = np.clip((xx / w + ragged - fade[0]) / (fade[1] - fade[0]), 0, 1) * np.clip((1 + ragged * .8 - yy / area) / .42, 0, 1)
    canvas = Canvas(w, spill, seed)
    canvas.paint(extended, weight, [(60, 210, .5, 0), (30, 100, .5, .16), (14, 50, .5, .12), (7, 24, .55, .12)])
    # Deepen the colour where it meets the ink so text on it stays readable.
    depth = np.clip(weight * 1.15, 0, 1)[..., None] * .42 + .58
    ink[:spill] = ink[:spill] * (1 - canvas.alpha[..., None]) + canvas.rgb * depth * canvas.alpha[..., None]
    data = np.dstack([ink, sheet])
    return Image.fromarray((np.clip(data, 0, 1) * 255 + .5).astype(np.uint8), 'RGBA')


def swash(width, height, color, under, seed, ends=(5, 14), dry=.35, shift=(2.5, 1.6), alpha=1.0, glow=.16):
    """Brush stroke with a darker stroke showing beneath it. Sizes are GUI pixels."""
    w, h = int(width * SCALE), int(height * SCALE)
    rng = np.random.default_rng(seed)
    dx, dy = (int(v * SCALE) for v in shift) if under else (0, 0)
    sw, sh = w - dx, h - dy
    reach = (ends[0] / width, ends[1] / width)
    mask = stroke(rng, sw, sh, 2.6, dry, reach, min(.09, 2 / height))
    ridge = noise(rng, sh, sw, 3, sw * .5) - .5
    paint = np.array(color, np.float32) / 255 * (1 + ridge[..., None] * glow)
    rgb, cover = np.zeros((h, w, 3), np.float32), np.zeros((h, w), np.float32)
    if under:
        below = stroke(rng, sw, sh, 2.6, dry, reach, min(.09, 2 / height))
        rgb[dy:, dx:] = np.array(under, np.float32) / 255
        cover[dy:, dx:] = below
    part = (slice(0, sh), slice(0, sw))
    out = mask + cover[part] * (1 - mask)
    rgb[part] = (paint * mask[..., None] + rgb[part] * (cover[part] * (1 - mask))[..., None]) / np.maximum(out, 1e-3)[..., None]
    cover[part] = out
    data = np.dstack([rgb, cover * alpha])
    return Image.fromarray((np.clip(data, 0, 1) * 255 + .5).astype(np.uint8), 'RGBA')


def back(width=26, height=20, seed=90, scale=6):
    """Small arrow to the left: a shaft and two short strokes for its head. Sizes are GUI pixels."""
    w, h = width * scale, height * scale
    rng = np.random.default_rng(seed)

    def brushed(length, breadth, angle, cx, cy):
        mask = Image.fromarray(stroke(rng, int(length * scale), int(breadth * scale), 4, .22, (.03, .16), .1)).rotate(angle, Image.BICUBIC, expand=True)
        layer = Image.new('F', (w, h))
        layer.paste(mask, (int(cx * scale - mask.width / 2), int(cy * scale - mask.height / 2)))
        return np.asarray(layer).clip(0, 1)
    arrow = np.maximum.reduce([brushed(20, 3.6, 0, 13.5, 9.6), brushed(10, 3.6, 41, 6.4, 6.6), brushed(10, 3.6, -41, 6.4, 12.6)])
    # A darker stroke beneath keeps it readable on bright paint.
    under = np.roll(arrow, (int(.9 * scale), int(.9 * scale)), (0, 1))
    under[:int(.9 * scale)], under[:, :int(.9 * scale)] = 0, 0
    cover = arrow + under * .85 * (1 - arrow)
    paint = np.array((240, 226, 196), np.float32) / 255 * (1 + (noise(rng, h, w, 4, w * .4)[..., None] - .5) * .16)
    rgb = (paint * arrow[..., None] + np.array(INK) * (under * .85 * (1 - arrow))[..., None]) / np.maximum(cover, 1e-3)[..., None]
    return Image.fromarray((np.clip(np.dstack([rgb, cover]), 0, 1) * 255 + .5).astype(np.uint8), 'RGBA')


def tip(band, seed, scale=4):
    """Plate behind hover cards, 100 GUI pixels wide. The compiler cuts it into nine parts; band adds a title stroke."""
    size = 100 * scale
    rng = np.random.default_rng(seed)
    grain = noise(rng, size, size, 3, size * .6)[..., None] - .5
    rgb, cover = np.array(INK, np.float32) * (1 + grain * .12), np.zeros((size, size), np.float32)
    edge = 7 * scale
    cover[edge:-edge, edge:-edge] = 1
    if band:
        top, height = 8 * scale, 15 * scale
        mask = stroke(rng, size - 2 * edge, height, 2.6, .2, (.01, .03), .06)[..., None]
        part = (slice(top, top + height), slice(edge, size - edge))
        rgb[part] = rgb[part] * (1 - mask) + np.array(SLATE, np.float32) / 255 * (1 + grain[part] * .12) * mask
    # A thin gold line, one pixel inside the plate.
    for offset in range(8 * scale, 8 * scale + scale // 2 + 1):
        for line in ((offset, slice(offset, size - offset)), (size - 1 - offset, slice(offset, size - offset)),
                     (slice(offset, size - offset), offset), (slice(offset, size - offset), size - 1 - offset)):
            rgb[line] = np.array((150, 122, 68), np.float32) / 255
    return Image.fromarray((np.clip(np.dstack([rgb, cover]), 0, 1) * 255 + .5).astype(np.uint8), 'RGBA')


def sheet(width, height, seed, band=34, ends=(6, 17), dry=.3):
    """White sheet of overlapping strokes with torn edges, used as a CSS mask for cards and pictures. Sizes are GUI pixels."""
    w, h = int(width * SCALE), int(height * SCALE)
    rng = np.random.default_rng(seed)
    cover = np.zeros((h, w), np.float32)
    count = max(1, round(height / (band * .62)))
    tall = h if count == 1 else int(h / (1 + (count - 1) * .62))
    for index in range(count):
        top = 0 if count == 1 else round(index * (h - tall) / (count - 1))
        reach = (rng.uniform(.5, 1) * ends[0] / width, rng.uniform(.5, 1) * ends[1] / width)
        mask = stroke(rng, w, tall, 4.2, dry, reach, min(.09, 3.6 / (tall / SCALE)))
        cover[top:top + tall] = np.maximum(cover[top:top + tall], mask)
    # The middle is closed, only the rim stays rough.
    inner = (int(4 * SCALE), int(ends[0] * SCALE), int(ends[1] * 1.1 * SCALE))
    cover[inner[0]:h - inner[0], inner[1]:w - inner[2]] = np.maximum(cover[inner[0]:h - inner[0], inner[1]:w - inner[2]], .97)
    data = np.dstack([np.ones((h, w, 3), np.float32), cover])
    return Image.fromarray((data.clip(0, 1) * 255 + .5).astype(np.uint8), 'RGBA')


def painted(source, width, height, seed, crop=(0, 0, 1, 1), saturation=1.25, lift=1.0, drawing=.14, fine=1, scale=3):
    """A picture painted over with visible strokes. drawing says how much of the original still
    shows through, and a smaller fine takes a smaller brush."""
    w, h = int(width * scale), int(height * scale)
    picture = Image.open(source).convert('RGB')
    iw, ih = picture.size
    picture = picture.crop((int(crop[0] * iw), int(crop[1] * ih), int(crop[2] * iw), int(crop[3] * ih)))
    # Fills the frame and cuts off what does not fit.
    factor = max(w / picture.width, h / picture.height)
    picture = picture.resize((round(picture.width * factor), round(picture.height * factor)), Image.LANCZOS)
    left, top = (picture.width - w) // 2, (picture.height - h) // 2
    picture = grade(picture.crop((left, top, left + w, top + h)), saturation, .05, lift)
    canvas = Canvas(w, h, seed)
    canvas.paint(picture, np.ones((h, w), np.float32), 
                 [(54, 170, .5, 0)] + [(breadth * fine, length * fine, .52, rest) for breadth, length, rest in ((28, 92, .12), (15, 50, .11), (8, 26, .13))])
    strokes = np.asarray(canvas.image().convert('RGB'), np.float32)
    return Image.fromarray((strokes * (1 - drawing) + np.asarray(picture, np.float32) * drawing).astype(np.uint8))


def grain(width, height, seed, strength=.1):
    """Streaks of a wide brush, laid over flat color so it looks painted."""
    w, h = width * 2, height * 2
    rng = np.random.default_rng(seed)
    ridge = noise(rng, h, w, 3, w * .4) * .6 + noise(rng, h, w, 9, w * .25) * .4 - .5
    light = (ridge > 0).astype(np.float32)[..., None]
    data = np.dstack([np.repeat(light, 3, 2), np.abs(ridge) * 2 * strength])
    return Image.fromarray((data.clip(0, 1) * 255 + .5).astype(np.uint8), 'RGBA')


def hall(name, seed, at=.5, lift=1.0):
    """Backdrop of a dungeon: its hall across the whole top, which runs out into ink."""
    half = .5 * (700 * .25 / 700) + .165
    top = min(max(at - half, 0), 1 - 2 * half)
    return backdrop(700, 360, SOURCES / 'Ariadne/src/main/rhea/assets' / f'entry-{name}.png', (0, top, 1, top + 2 * half), 158, seed, (-.6, -.3), lift)


TOWN, CASTLE, HARBOUR = (.065, .28, .72, .597), (.21, .25, .93, .676), (.10, .22, .66, .687)
RED_SET = dict(color=RED, under=RED_UNDER)
GREEN_SET = dict(color=GREEN, under=GREEN_UNDER)
SLATE_SET = dict(color=SLATE, under=SLATE_UNDER, glow=.12)
STEEL_SET = dict(color=STEEL, under=STEEL_UNDER, glow=.12)
PANEL_SET = dict(color=PANEL, under=None, glow=.07, ends=(5, 7), dry=.2)
TAB_SET = dict(color=(20, 26, 29), under=None, glow=.12, alpha=.9)

MENUS = {
    'aergia': ('Aergia/src/main/rhea/assets', {
        'backdrop': lambda: backdrop(560, 333, 'erethon-arvisburg.webp', TOWN, 104, 11, (.45, .64)),
        'tab-on': lambda: swash(132, 30, **RED_SET, seed=21),
        'tab': lambda: swash(132, 30, **TAB_SET, seed=22),
        'card-1': lambda: swash(263, 81, **SLATE_SET, seed=23, ends=(6, 20)),
        'card-2': lambda: swash(263, 81, **SLATE_SET, seed=24, ends=(6, 20)),
        'row-1': lambda: swash(263, 36, **SLATE_SET, seed=25),
        'row-2': lambda: swash(263, 36, **SLATE_SET, seed=26),
        'button': lambda: swash(263, 36, **RED_SET, seed=30, ends=(6, 20)),
        'button-quiet': lambda: swash(263, 36, **STEEL_SET, seed=32, ends=(6, 20)),
        'wide': lambda: backdrop(700, 360, 'erethon-arvisburg.webp', (.0, .20, 1, .62), 112, 19, (-.5, -.2)),
        'grain': lambda: grain(482, 152, 77),
        'sheet-tall': lambda: sheet(214, 226, 33, band=42, ends=(6, 15)),
        'sheet-tile': lambda: sheet(226, 110, 34, ends=(6, 19)),
        'sheet-strip': lambda: sheet(166, 52, 35, ends=(5, 15)),
        'sheet-portrait': lambda: sheet(330, 196, 36, band=42, ends=(6, 22)),
        'sheet-fact': lambda: sheet(168, 54, 37, ends=(5, 13)),
        'faction.webp': lambda: painted(SOURCES / 'Factions/src/main/rhea/assets/alliance-1.png', 226, 110, 223, (0, .05, 1, 1), 1.3, 1.0, .25, .6),
    }),
    'factions': ('Factions/src/main/rhea/assets', {
        'backdrop': lambda: backdrop(700, 360, 'erethon-arvisburg.webp', (.0, .285, .80, .583), 100, 12, (.45, .62)),
        'tip-plain': lambda: tip(False, 70),
        'tip-card': lambda: tip(True, 71),
        'tier': lambda: swash(131, 70, **SLATE_SET, seed=72, ends=(4, 9)),
        'todo': lambda: swash(440, 39, **SLATE_SET, seed=73, ends=(5, 22)),
        'hint': lambda: swash(545, 34, **SLATE_SET, seed=74, ends=(6, 28)),
        'entry': lambda: swash(262, 36, **SLATE_SET, seed=75),
        'filter-on': lambda: swash(86, 25, **RED_SET, seed=76, ends=(3, 7)),
        'filter': lambda: swash(86, 25, **STEEL_SET, seed=77, ends=(3, 7)),
        'tab-on': lambda: swash(131, 31, **RED_SET, seed=41),
        'tab': lambda: swash(131, 31, **TAB_SET, seed=42),
        'card-1': lambda: swash(220, 78, **SLATE_SET, seed=43, ends=(6, 18)),
        'card-2': lambda: swash(220, 78, **SLATE_SET, seed=44, ends=(6, 18)),
        'row-1': lambda: swash(230, 30, **SLATE_SET, seed=45),
        'row-2': lambda: swash(230, 30, **SLATE_SET, seed=46),
        'row-3': lambda: swash(230, 30, **SLATE_SET, seed=47),
        'band': lambda: swash(676, 36, **SLATE_SET, seed=48, ends=(7, 34)),
        'panel': lambda: swash(445, 212, **PANEL_SET, seed=49),
        'panel-wide': lambda: swash(682, 212, **PANEL_SET, seed=50),
        'option': lambda: swash(414, 25, **STEEL_SET, seed=52, ends=(5, 20)),
        'option-half': lambda: swash(207, 25, **STEEL_SET, seed=53, ends=(4, 10)),
        'button': lambda: swash(122, 29, **RED_SET, seed=54, ends=(4, 10)),
        'button-quiet': lambda: swash(122, 29, **STEEL_SET, seed=55, ends=(4, 10)),
        'chip-on': lambda: swash(74, 25, **RED_SET, seed=56, ends=(3, 6)),
        'chip': lambda: swash(74, 25, **STEEL_SET, seed=57, ends=(3, 6)),
        'grain': lambda: grain(482, 152, 77),
        'sheet-banner': lambda: sheet(220, 284, 58, band=46, ends=(5, 9)),
        'title': lambda: swash(420, 44, (13, 18, 20), None, 59, ends=(14, 34), alpha=.88),
        **{f'alliance-{i}.webp': (lambda i=i: painted(SOURCES / 'Factions/src/main/rhea/assets' / f'alliance-{i}.png', 220, 132, 210 + i, drawing=.3, fine=.55))
           for i in range(3)},
    }),
    'athena': ('Athena/src/main/rhea/assets', {
        'backdrop-town': lambda: backdrop(400, 522, 'erethon-arvisburg.webp', HARBOUR, 128, 13, (.46, .74)),
        'backdrop-forest': lambda: backdrop(400, 522, 'erethon-forest.webp', (.04, .28, .76, .715), 128, 14, (.46, .74), 1.45),
        'tab-on': lambda: swash(123, 32, **RED_SET, seed=61, ends=(4, 11)),
        'tab': lambda: swash(123, 32, **TAB_SET, seed=62, ends=(4, 11)),
        'panel': lambda: swash(388, 394, **PANEL_SET, seed=63),
        'button-small': lambda: swash(92, 29, **STEEL_SET, seed=64, ends=(4, 8)),
    }),
    'hecate': ('ErethonSkills/Hecate/src/main/rhea/assets', {
        'backdrop': lambda: backdrop(400, 549, 'erethon-forest.webp', (.04, .30, .76, .714), 122, 15, (.50, .74), 1.45),
        'choice-on': lambda: swash(124, 70, **RED_SET, seed=71, ends=(4, 10)),
        'choice': lambda: swash(124, 70, **SLATE_SET, seed=72, ends=(4, 10)),
        'panel': lambda: swash(390, 392, **PANEL_SET, seed=73),
        'ability-1': lambda: swash(181, 45, **SLATE_SET, seed=74, ends=(5, 12)),
        'ability-2': lambda: swash(181, 45, **SLATE_SET, seed=75, ends=(5, 12)),
        'button': lambda: swash(155, 35, **RED_SET, seed=76, ends=(4, 12)),
        'wide': lambda: backdrop(700, 360, 'erethon-forest.webp', (.0, .30, .80, .62), 92, 18, (.34, .52), 1.45),
        'grain': lambda: grain(482, 152, 77),
        'sheet-card': lambda: sheet(186, 98, 78),
        'sheet-hero': lambda: sheet(482, 152, 79, ends=(6, 26)),
        'sheet-ability': lambda: sheet(157, 44, 80, ends=(5, 13)),
        'sheet-tab': lambda: sheet(106, 27, 81, ends=(4, 11)),
    }),
    'atlas': ('Atlas/src/main/rhea/assets', {}),
    'questsxl': ('QuestsXL/plugin/src/main/rhea/assets', {}),
    'ariadne': ('Ariadne/src/main/rhea/assets', {
        'backdrop': lambda: backdrop(540, 306, 'erethon-forest.webp', (.04, .30, .76, .60), 98, 17, (.50, .74), 1.45),
        'card-1': lambda: swash(168, 212, **SLATE_SET, seed=101, ends=(5, 9)),
        'card-2': lambda: swash(168, 212, **SLATE_SET, seed=102, ends=(5, 9)),
        'card-3': lambda: swash(168, 212, **SLATE_SET, seed=103, ends=(5, 9)),
        'button-small': lambda: swash(110, 28, **STEEL_SET, seed=104, ends=(4, 8)),
        'button-yes': lambda: swash(110, 28, **GREEN_SET, seed=105, ends=(4, 8)),
        'tile-1': lambda: swash(160, 49, **SLATE_SET, seed=106, ends=(5, 10)),
        'tile-2': lambda: swash(160, 49, **SLATE_SET, seed=107, ends=(5, 10)),
        'tile-3': lambda: swash(160, 49, **SLATE_SET, seed=108, ends=(5, 10)),
        'grain': lambda: grain(482, 152, 77),
        'sheet-card': lambda: sheet(220, 54, 109, ends=(6, 18)),
        'sheet-step': lambda: sheet(107, 27, 110, ends=(4, 11)),
        'hall-buried_halls.webp': lambda: hall('buried_halls', 120, .58, 1.25),
        'hall-brood_nest.webp': lambda: hall('brood_nest', 121, .52, 1.1),
        'hall-rotterswall_crypt.webp': lambda: hall('rotterswall_crypt', 122, .5, 1.1),
        'hall-gilded_temple.webp': lambda: hall('gilded_temple', 123, .58, 1.1),
        'hall-twice_born.webp': lambda: hall('twice_born', 124, .42, 1.1),
        'hall-dungeon.webp': lambda: hall('dungeon', 125, .55, 1.15),
    }),
    'hephaestus': ('Hephaestus/src/main/rhea/assets', {
        'backdrop': lambda: backdrop(432, 306, 'erethon-arvisburg.webp', CASTLE, 98, 16, (.66, .86)),
        'row-1': lambda: swash(404, 30, **SLATE_SET, seed=81, ends=(5, 18)),
        'row-2': lambda: swash(404, 30, **SLATE_SET, seed=82, ends=(5, 18)),
        'button': lambda: swash(190, 32, **RED_SET, seed=83, ends=(4, 14)),
        'button-small': lambda: swash(60, 32, **STEEL_SET, seed=84, ends=(3, 6)),
    }),
}

for folder, images in MENUS.values():
    images['back'] = back

if __name__ == '__main__':
    for argument in sys.argv[1:] or MENUS:
        name, _, only = argument.partition(':')
        folder, images = MENUS[name]
        target = SOURCES / folder
        target.mkdir(parents=True, exist_ok=True)
        for image, make in images.items():
            if only and image != only:
                continue
            file = target / (f'paint-{image}' if '.' in image else f'paint-{image}.png')
            make().save(file, **(dict(optimize=True) if file.suffix == '.png' else dict(quality=90, method=6)))
            print(name, image, file.stat().st_size // 1024, 'KB')
