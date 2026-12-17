"""Brush tools for the painted Erethon menus: dry-brush masks and stroke-based painting."""
import numpy as np
from PIL import Image, ImageFilter


def smooth(values, size, axis):
    """Box blur along one axis, applied twice so it stays soft."""
    size = max(1, int(size))
    for _ in range(2):
        pad = [(0, 0)] * values.ndim
        pad[axis] = (size // 2 + 1, size - size // 2)
        total = np.cumsum(np.pad(values, pad, mode='edge'), axis=axis)
        ahead = np.take(total, range(size, total.shape[axis]), axis=axis)
        behind = np.take(total, range(0, total.shape[axis] - size), axis=axis)
        values = np.take((ahead - behind) / size, range(values.shape[axis]), axis=axis)
    return values


def noise(rng, height, width, coarse_y, coarse_x):
    """Smooth noise between 0 and 1 with the given feature size."""
    small = rng.random((max(2, int(height / coarse_y) + 2), max(2, int(width / coarse_x) + 2))).astype(np.float32)
    return np.asarray(Image.fromarray(small).resize((width, height), Image.BICUBIC)).clip(0, 1)


def stroke(rng, width, height, bristle=3, dry=.35, ends=(.04, .12), wobble=.06):
    """Alpha of one horizontal dry-brush stroke. ends is the ragged part on the left and right."""
    y = np.linspace(0, 1, height, dtype=np.float32)[:, None]
    x = np.linspace(0, 1, width, dtype=np.float32)[None, :]
    # Each hair of the brush starts and lifts at its own point, in clumps and one by one.
    def hairs(clump):
        fine = noise(rng, height, 1, bristle, 1)[:, :1]
        wide = noise(rng, height, 1, height / clump, 1)[:, :1]
        return np.clip(.55 * fine + .6 * wide - .08, 0, 1)
    left = ends[0] * hairs(4)
    right = 1 - ends[1] * hairs(3.5)
    streak = noise(rng, height, width, bristle, width * .35) * .7 + noise(rng, height, width, bristle * .8, width * .12) * .3
    # Paint runs out towards the end of the stroke, so gaps open between the hairs.
    empty = np.clip((x - (1 - ends[1] * 2.6)) / (ends[1] * 2.6), 0, 1) ** 1.3 * .62
    empty = np.maximum(empty, np.clip(1 - x / (ends[0] * 2 + .001), 0, 1) ** 2 * .45) * (dry / .35)
    top = wobble * (noise(rng, 1, width, 1, width / 5) + .5 * noise(rng, 1, width, 1, width / 22))
    bottom = wobble * (noise(rng, 1, width, 1, width / 4) + .5 * noise(rng, 1, width, 1, width / 18))
    rim = np.minimum(y - top, 1 - bottom - y) * height / max(1.2, bristle * .5)
    span = np.minimum(x - left, right - x) * width / max(2, bristle)
    alpha = np.clip((streak - empty) * 9 + .4, 0, 1) * np.clip(rim, 0, 1) * np.clip(span, 0, 1)
    return alpha.clip(0, 1).astype(np.float32)


class Canvas:
    """Straight-alpha painting surface."""
    def __init__(self, width, height, seed):
        self.width, self.height = width, height
        self.rgb = np.zeros((height, width, 3), np.float32)
        self.alpha = np.zeros((height, width), np.float32)
        self.rng = np.random.default_rng(seed)
        self.sprites = {}

    def sprite(self, length, breadth, angle, variant):
        key = (length, breadth, angle, variant)
        if key not in self.sprites:
            rng = np.random.default_rng(variant * 7919 + breadth)
            mask = stroke(rng, length, breadth, max(1.5, breadth / 14), .3, (.06, .22), .12)
            ridge = noise(rng, breadth, length, max(1.2, breadth / 16), length) - .5
            images = [Image.fromarray(part).rotate(angle, Image.BICUBIC, expand=True) for part in (mask, ridge * mask)]
            self.sprites[key] = [np.asarray(images[0]).clip(0, 1), np.asarray(images[1])]
        return self.sprites[key]

    def dab(self, cx, cy, length, breadth, angle, color, opacity=1.0, relief=.16):
        mask, ridge = self.sprite(int(length), max(3, int(breadth)), int(round(angle / 7.5) * 7.5) % 360, int(self.rng.integers(7)))
        h, w = mask.shape
        x0, y0 = int(cx - w / 2), int(cy - h / 2)
        ax, ay, bx, by = max(0, x0), max(0, y0), min(self.width, x0 + w), min(self.height, y0 + h)
        if bx <= ax or by <= ay:
            return
        part = (slice(ay - y0, by - y0), slice(ax - x0, bx - x0))
        area = (slice(ay, by), slice(ax, bx))
        a = mask[part] * opacity
        paint = np.clip(color + (ridge[part] * relief * (.35 + color.mean()))[..., None], 0, 1)
        under = self.alpha[area]
        out = a + under * (1 - a)
        self.rgb[area] = np.clip((paint * a[..., None] + self.rgb[area] * (under * (1 - a))[..., None]) / np.maximum(out, 1e-3)[..., None], 0, 1)
        self.alpha[area] = out

    def paint(self, picture, weight, layers, opacity=.95):
        """Paints a picture with strokes that follow its shapes. weight (0-1) says where paint may start."""
        reference = np.asarray(picture.convert('RGB').resize((self.width, self.height), Image.LANCZOS), np.float32) / 255
        light = reference @ np.array([.3, .59, .11], np.float32)
        for breadth, length, spacing, threshold in layers:
            blur = Image.fromarray((reference * 255).astype(np.uint8)).filter(ImageFilter.GaussianBlur(breadth * .32))
            colors = np.asarray(blur, np.float32) / 255
            soft = smooth(smooth(light, breadth * .5, 0), breadth * .5, 1)
            gy, gx = np.gradient(soft)
            xx, yy, xy = (smooth(smooth(v, breadth, 0), breadth, 1) for v in (gx * gx, gy * gy, gx * gy))
            tangent = np.degrees(.5 * np.arctan2(2 * xy, xx - yy)) + 90
            strength = np.sqrt((xx - yy) ** 2 + 4 * xy ** 2)
            step = max(2, int(breadth * spacing))
            ys, xs = np.mgrid[0:self.height:step, 0:self.width:step]
            points = np.stack([ys.ravel(), xs.ravel()], 1).astype(np.float32)
            points += self.rng.uniform(-.6, .6, points.shape) * step
            self.rng.shuffle(points)
            for py, px in points:
                iy, ix = int(np.clip(py, 0, self.height - 1)), int(np.clip(px, 0, self.width - 1))
                w = weight[iy, ix]
                if self.rng.random() > w ** 1.5 * 1.15 or w < .06:
                    continue
                color = colors[iy, ix]
                if threshold and np.abs(self.rgb[iy, ix] - color).sum() * self.alpha[iy, ix] < threshold and self.alpha[iy, ix] > .9:
                    continue
                flat = strength[iy, ix] < 2e-6
                angle = -tangent[iy, ix] if not flat else self.rng.normal(8, 14)
                color = np.clip(color * self.rng.normal(1, .045) + self.rng.normal(0, .012, 3), 0, 1).astype(np.float32)
                self.dab(px, py, length * self.rng.uniform(.75, 1.25), breadth * self.rng.uniform(.8, 1.15),
                         angle + self.rng.normal(0, 6), color, opacity)

    def image(self):
        data = np.dstack([self.rgb, self.alpha])
        return Image.fromarray((np.clip(data, 0, 1) * 255 + .5).astype(np.uint8), 'RGBA')


def grade(picture, saturation=1.12, warmth=.04, lift=1.05):
    """Warm light and cool shadow, as in a colour study."""
    data = np.asarray(picture.convert('RGB'), np.float32) / 255
    light = (data @ np.array([.3, .59, .11], np.float32))[..., None]
    data = light + (data - light) * saturation
    data = data * lift + (light - .45) * np.array([1, .35, -1], np.float32) * warmth * 2
    return Image.fromarray((np.clip(data, 0, 1) * 255).astype(np.uint8))
