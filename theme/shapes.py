"""Addon for brush.py: strokes that are not straight. Round washes, bowed and tapered strokes, dabs and swatches.

A dialog has to cover the window of Minecraft behind it, so paint.py only makes strokes that fill a rectangle. Where
nothing has to be covered, these shapes look less like boxes: on pages with room around their parts and on the website.

Usage: python shapes.py <folder> [name ...]      for example: python shapes.py ../../Athena/src/main/rhea/assets wash-1
Paints the examples in SHAPES. In a script of your own, import the functions and give them your sizes and colours.
Needs Pillow and numpy. Every result is seeded, so running it again gives the same files.
"""
import sys
from pathlib import Path
from brush import *
import paint
from paint import GREEN, GREEN_UNDER, PANEL, RED, RED_UNDER, SLATE, SLATE_UNDER, STEEL, STEEL_UNDER


def circular(rng, height, width, coarse_y, coarse_x):
    """Smooth noise whose right side continues on its left."""
    small = rng.random((max(2, int(height / coarse_y) + 2), max(3, int(width / coarse_x)))).astype(np.float32)
    wide = Image.fromarray(np.concatenate([small] * 3, 1)).resize((width * 3, height), Image.BICUBIC)
    return np.asarray(wide)[:, width:2 * width].clip(0, 1)


def bend(alpha, bow=0.0, tilt=0.0, taper=(.0, .0), sharp=2.4):
    """Bends a stroke. bow and tilt are parts of its height, taper is how much thinner it gets on the left and right."""
    height, width = alpha.shape
    x = np.linspace(-1, 1, width, dtype=np.float32)
    middle = height / 2 + height * (bow * (x ** 2 - .4) + tilt * x / 2)
    ends = np.where(x < 0, taper[0], taper[1]) * np.abs(x) ** sharp
    size = np.maximum(.08, (1 - abs(bow) - abs(tilt)) * (1 - ends))
    source = (np.arange(height, dtype=np.float32)[:, None] - middle) / size + height / 2
    low = np.floor(source).astype(int)
    part = source - low
    columns = np.arange(width)[None, :]

    def pick(rows):
        return np.where((rows >= 0) & (rows < height), alpha[np.clip(rows, 0, height - 1), columns], 0)
    return pick(low) * (1 - part) + pick(low + 1) * part


def layered(shape, height, width, color, under, rng, shift, glow, angle=0.0, alpha=1.0):
    """Colours a shape and lets a darker one show beneath it. shape() gives a new alpha each time, sizes are pixels."""
    dx, dy = shift if under else (0, 0)
    ridge = noise(rng, height, width, paint.SCALE * 1.2, width * .5) - .5
    if angle:
        big = Image.fromarray(noise(rng, height * 2, width * 2, paint.SCALE * 1.2, width * .5) - .5).rotate(angle, Image.BICUBIC)
        ridge = np.asarray(big)[height // 2:height // 2 + height, width // 2:width // 2 + width]
    rgb = np.array(color, np.float32) / 255 * (1 + ridge[..., None] * glow)
    top = np.zeros((height, width), np.float32)
    top[:height - dy or None, :width - dx or None] = shape(height - dy, width - dx)
    if not under:
        cover = top
    else:
        below = np.zeros((height, width), np.float32)
        below[dy:, dx:] = shape(height - dy, width - dx)
        cover = top + below * (1 - top)
        dark = np.array(under, np.float32) / 255
        rgb = (rgb * top[..., None] + dark * (below * (1 - top))[..., None]) / np.maximum(cover, 1e-3)[..., None]
    return Image.fromarray((np.clip(np.dstack([rgb, cover * alpha]), 0, 1) * 255 + .5).astype(np.uint8), 'RGBA')


def rounded(rng, height, width, radius, bristle=5, dry=.95, wobble=3, rim=24, halo=.5, askew=0):
    """Alpha of an area painted around its own edge: round corners and streaks that follow them. Sizes are pixels.

    halo is the strength of an earlier, thinner coat that shows around it. askew moves the corners by up to that much, so
    the sides are not parallel.
    """
    yy, xx = np.mgrid[0:height, 0:width].astype(np.float32) + .5
    if askew:
        u, v, move = xx / width, yy / height, rng.uniform(0, askew, 8)
        xx = xx - (move[0] * (1 - v) + move[1] * v) * (1 - u) * 2 * (u < .5) + (move[2] * (1 - v) + move[3] * v) * u * 2 * (u >= .5)
        yy = yy - (move[4] * (1 - u) + move[5] * u) * (1 - v) * 2 * (v < .5) + (move[6] * (1 - u) + move[7] * u) * v * 2 * (v >= .5)
    radius = min(radius, height / 2, width / 2)
    qx, qy = np.abs(xx - width / 2) - (width / 2 - radius), np.abs(yy - height / 2) - (height / 2 - radius)
    depth_at = radius - np.hypot(np.maximum(qx, 0), np.maximum(qy, 0)) - np.minimum(np.maximum(qx, qy), 0)
    # Where along the edge a pixel is, as a part of the whole way around
    around = np.arctan2((yy - height / 2) / height, (xx - width / 2) / width) / (2 * np.pi) + .5
    length, depth = max(64, int(width + height) * 2), int(max(height, width) / 2 + 3)
    column = np.minimum((around * length).astype(int), length - 1)

    def coat(inset, spread):
        edge = circular(rng, 2, length, 1, 150)[0] * .7 + circular(rng, 2, length, 1, 40)[0] * .3
        streaks = circular(rng, depth, length, bristle, length * .11) * .7 + circular(rng, depth, length, bristle * .7, length * .04) * .3
        # The brush runs dry on parts of the way, there its hairs show
        worn = np.clip(circular(rng, 2, length, 1, length * .16)[0] * 2.4 - .75, 0, 1)
        inside = depth_at - inset - edge[column] * spread
        low = np.clip(np.floor(inside).astype(int), 0, depth - 2)
        part = np.clip(inside - low, 0, 1)
        hairs = streaks[low, column] * (1 - part) + streaks[low + 1, column] * part
        gaps = np.clip(1 - inside / rim, 0, 1) ** .8 * worn[column] * dry
        return np.clip((hairs - gaps) * 7 + .5, 0, 1) * np.clip(inside, 0, 1)
    top = coat(wobble * (1.4 if halo else 0), wobble * 2.2)
    return (np.maximum(top, coat(0, wobble * 2.6) * halo) if halo else top).astype(np.float32)


def wash(width, height, color, under, seed, radius=26, angle=0.0, shift=(1.4, 1.2), glow=.12, alpha=1.0, **options):
    """Round area for text. angle turns the grain of the paint."""
    scale = paint.SCALE
    rng = np.random.default_rng(seed)
    # Small dabs would lose their shape with the edge of a large area
    small = min(1, min(width, height) / 130)
    options = {'bristle': 1.9 * scale, 'wobble': 1.9 * scale * small, 'rim': 14 * scale * small, 'askew': 3.5 * scale * small, **options}
    return layered(lambda h, w: rounded(rng, h, w, radius * scale, **options), height * scale, width * scale, color, under, rng,
                   tuple(int(v * scale) for v in shift), glow, angle, alpha)


def fringe(width, height, seed, ground=.7, wave=.17, reach=(.4, .95), breadth=(.16, .46), lean=62, count=None):
    """Alpha of a torn edge: closed at the bottom, with short strokes that sweep upwards. In pixels."""
    rng = np.random.default_rng(seed)
    x = np.arange(width)
    line = (ground + wave * 2 * (noise(rng, 2, width, 1, width / 5)[0] - .5)) * height
    slant = (noise(rng, 2, width, 1, width / 9)[0] - .5) * 2 * lean
    cover = np.zeros((height, width), np.float32)
    count = count or width // 17
    for index, at in enumerate(np.linspace(-20, width + 20, count) + rng.uniform(-8, 8, count)):
        here = int(np.clip(at, 0, width - 1))
        length, thick = rng.uniform(*reach) * height, rng.uniform(*breadth) * height
        mask = stroke(rng, int(length), max(6, int(thick)), 3.4, .5, (.05, .4), .08)
        turned = Image.fromarray(bend(mask, rng.uniform(-.12, .12), 0, (.0, .5))).rotate(90 - slant[here] - rng.normal(0, 17), Image.BICUBIC, expand=True)
        layer = np.asarray(turned).clip(0, 1) * (.42 if index % 4 == 0 else 1)
        h, w = layer.shape
        top, left = int(line[here] - h * rng.uniform(.55, .8)), int(at - w / 2)
        ay, ax, by, bx = max(0, top), max(0, left), min(height, top + h), min(width, left + w)
        if by > ay and bx > ax:
            area = (slice(ay, by), slice(ax, bx))
            cover[area] = np.maximum(cover[area], layer[ay - top:by - top, ax - left:bx - left])
    return np.maximum(cover, np.clip((np.arange(height)[:, None] - line[None, x]) / 3, 0, 1)).astype(np.float32)


def sweep(width, height, color, under, seed, bow=.1, tilt=.0, taper=(.35, .55), ends=(8, 22), dry=.35, shift=(2, 1.4), glow=.16, flip=False, alpha=1.0):
    """Bowed stroke that gets thinner towards its ends. flip paints it from right to left."""
    scale = paint.SCALE
    rng = np.random.default_rng(seed)

    def shape(h, w):
        mask = stroke(rng, w, h, 1.3 * scale, dry, (ends[0] / width, ends[1] / width), min(.09, 2 / height))
        mask = bend(mask, bow, tilt, taper)
        return mask[:, ::-1] if flip else mask
    return layered(shape, height * scale, width * scale, color, under, rng, tuple(int(v * scale) for v in shift), glow, alpha=alpha)


def swatch(width, height, seed, strokes=4, angle=-6.0, ends=(.05, .12), bristle=7, dry=.3, bow=.0, uneven=.09, overlap=1.55):
    """Alpha of an area filled with a few wide strokes of different length, for example to cut out a picture. In pixels."""
    rng = np.random.default_rng(seed)
    cover = np.zeros((height, width), np.float32)
    lean = abs(np.sin(np.radians(angle))) * width
    breadth = int(max(8, (height - lean) / (1 + (strokes - 1) / overlap)))
    for index in range(strokes):
        part = index / max(1, strokes - 1)
        # Strokes in the middle are longer, so the whole becomes round
        bulge = (1 - np.sin(np.pi * (.18 + .64 * part))) * uneven * 2.2
        left, right = (bulge + rng.uniform(0, uneven) for _ in range(2))
        length = int(width * (1 - left - right))
        mask = stroke(rng, length, breadth, bristle, dry, (rng.uniform(.6, 1) * ends[0], rng.uniform(.6, 1) * ends[1]), .06)
        mask = bend(mask, bow + rng.uniform(-.03, .03), 0, (.22, .3))
        if index % 2:
            mask = mask[:, ::-1]
        turned = Image.fromarray(mask).rotate(-angle + rng.uniform(-1.2, 1.2), Image.BICUBIC, expand=True)
        layer = Image.new('F', (width, height))
        middle = lean / 2 + breadth / 2 + part * (height - lean - breadth)
        layer.paste(turned, (int(width * left + length / 2 - turned.width / 2), int(middle - turned.height / 2)))
        cover = np.maximum(cover, np.asarray(layer).clip(0, 1))
    return cover


def along(points, height, width, mask):
    """Lays a horizontal stroke along a line of (x, y) points, so it turns with it. In pixels."""
    line = np.array(points, np.float32)
    far = np.concatenate([[0], np.cumsum(np.hypot(*np.diff(line, axis=0).T))])
    steps = np.linspace(0, far[-1], max(24, int(far[-1] / 5)), dtype=np.float32)
    px, py = np.interp(steps, far, line[:, 0]), np.interp(steps, far, line[:, 1])
    tx, ty = np.gradient(px), np.gradient(py)
    size = np.maximum(np.hypot(tx, ty), 1e-6)
    tx, ty = tx / size, ty / size
    yy, xx = np.mgrid[0:height, 0:width].astype(np.float32)
    best, step = np.full((height, width), np.inf, np.float32), np.zeros((height, width), int)
    for index in range(len(steps)):
        gap = (xx - px[index]) ** 2 + (yy - py[index]) ** 2
        near = gap < best
        best[near], step[near] = gap[near], index
    dx, dy = xx - px[step], yy - py[step]
    at = (steps[step] + dx * tx[step] + dy * ty[step]) / far[-1] * (mask.shape[1] - 1)
    across = dy * tx[step] - dx * ty[step] + mask.shape[0] / 2
    inside = (at >= 0) & (at <= mask.shape[1] - 1) & (across >= 0) & (across <= mask.shape[0] - 1)
    u, v = np.clip(at, 0, mask.shape[1] - 1.001), np.clip(across, 0, mask.shape[0] - 1.001)
    x, y = u.astype(int), v.astype(int)
    fx, fy = u - x, v - y
    x1, y1 = np.minimum(x + 1, mask.shape[1] - 1), np.minimum(y + 1, mask.shape[0] - 1)
    value = (mask[y, x] * (1 - fx) + mask[y, x1] * fx) * (1 - fy) + (mask[y1, x] * (1 - fx) + mask[y1, x1] * fx) * fy
    return np.where(inside, value, 0).astype(np.float32)


def arrow(points, height, width, seed, thick=16, head=46, spread=36):
    """Alpha of an arrow that follows a line of (x, y) points and ends in two short strokes. In pixels."""
    rng = np.random.default_rng(seed)
    line = np.array(points, np.float32)
    far = np.concatenate([[0], np.cumsum(np.hypot(*np.diff(line, axis=0).T))])
    length = int(far[-1])
    line = np.stack([np.interp(np.linspace(0, length, max(24, length // 4)), far, line[:, axis]) for axis in (0, 1)], 1)
    cover = along(line, height, width, stroke(rng, length, thick, 2.6, .5, (min(.2, 16 / length), min(.2, 10 / length)), .2))
    tip = line[-1]
    # Where the line comes from, a little before its end
    back = line[np.argmin(np.abs(np.hypot(*(line - tip).T) - head * .8))] - tip
    turn = np.arctan2(back[1], back[0])
    for side in (-1, 1):
        angle = turn + side * np.radians(spread + rng.uniform(-3, 3))
        reach = head * rng.uniform(.92, 1.1)
        mask = bend(stroke(rng, int(reach), int(thick * 1.15), 2.4, .4, (.08, .4), .1), 0, 0, (.1, .55))
        end = tip + reach * np.array([np.cos(angle), np.sin(angle)])
        middle = (tip + end) / 2 + side * reach * .06 * np.array([-np.sin(angle), np.cos(angle)])
        cover = np.maximum(cover, along([tip - (end - tip) * .08, middle, end], height, width, mask))
    return cover


def splash(cover, seed, drops=14, size=(3, 11)):
    """Adds small drops of paint around a shape. In pixels."""
    rng = np.random.default_rng(seed)
    height, width = cover.shape
    result = cover.copy()
    for _ in range(drops):
        turn, far = rng.uniform(0, 2 * np.pi), rng.uniform(.9, .985)
        cx, cy = width / 2 * (1 + np.cos(turn) * far), height / 2 * (1 + np.sin(turn) * far)
        long, thin = rng.uniform(*size), rng.uniform(.35, .8)
        yy, xx = np.mgrid[0:height, 0:width].astype(np.float32)
        along, across = (xx - cx) * np.cos(turn) + (yy - cy) * np.sin(turn), -(xx - cx) * np.sin(turn) + (yy - cy) * np.cos(turn)
        result = np.maximum(result, np.clip((1 - np.hypot(along / long, across / (long * thin))) * long * .5, 0, 1))
    return result


def cutout(alpha):
    """White picture with the given alpha, for CSS masks."""
    return Image.fromarray((np.dstack([np.ones((*alpha.shape, 3), np.float32), alpha]).clip(0, 1) * 255 + .5).astype(np.uint8), 'RGBA')


RED_SET, GREEN_SET = dict(color=RED, under=RED_UNDER), dict(color=GREEN, under=GREEN_UNDER)
SLATE_SET, STEEL_SET = dict(color=SLATE, under=SLATE_UNDER), dict(color=STEEL, under=STEEL_UNDER)
SHAPES = {
    'wash-1': lambda: wash(260, 150, **SLATE_SET, seed=301),
    'wash-2': lambda: wash(260, 150, **SLATE_SET, seed=302, angle=24, radius=38),
    'wash-dark': lambda: wash(260, 150, PANEL, None, seed=303, angle=-12),
    'sweep-red': lambda: sweep(150, 34, **RED_SET, seed=304),
    'sweep-green': lambda: sweep(150, 34, **GREEN_SET, seed=305, bow=-.1, flip=True),
    'sweep-quiet': lambda: sweep(150, 34, **STEEL_SET, seed=306, bow=.0, tilt=-.12),
    'arrow': lambda: cutout(arrow([(12, 44), (50, 38), (100, 36), (150, 38), (186, 43)], 80, 200, 309)),
    'dab-red': lambda: wash(40, 40, **RED_SET, seed=307, radius=20),
    'dab-quiet': lambda: wash(40, 40, **STEEL_SET, seed=308, radius=20),
}

if __name__ == '__main__':
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    target = Path(sys.argv[1])
    target.mkdir(parents=True, exist_ok=True)
    for name in sys.argv[2:] or SHAPES:
        SHAPES[name]().save(target / f'paint-{name}.png', optimize=True)
        print(name, (target / f'paint-{name}.png').stat().st_size // 1024, 'KB')
