#!/usr/bin/env python3
"""Generates the Isoline wallpapers: contour lines of one smooth height field.

Both themes draw the same terrain, so switching the theme keeps the picture and
changes only the colors. Needs numpy and Pillow.

    generate_wallpapers.py [--seed N] OUT_DIR

Writes isoline_wallpaper_dark.png and isoline_wallpaper_light.png at 2560x2560.
The image is square so it also fills landscape. A portrait phone shows about the
central 45% of the width, so the composition has to work inside that strip.
"""

import argparse
import pathlib

import numpy as np
from PIL import Image

SIZE = 2560
SEED = 23

# Keep in sync with overlay/IsolineColorsOverlay: the key colors of each theme.
THEMES = {
    "dark": {"background": (0, 0, 0), "line": (0xC4, 0xF9, 0x4F), "strength": 0.72},
    "light": {"background": (255, 255, 255), "line": (0xFF, 0x00, 0x80), "strength": 0.62},
}

CONTOUR_STEP = 0.16        # height difference between neighboring lines
MAJOR_EVERY = 5            # every Nth line is an index contour, as on a topographic map
MINOR_WIDTH = 1.0          # line half-widths in pixels
MAJOR_WIDTH = 2.2
MINOR_OPACITY = 0.34
MAJOR_OPACITY = 1.0


def height_field(size, seed):
    """Low-frequency noise: white noise filtered in the frequency domain."""
    rng = np.random.default_rng(seed)
    frequency_y = np.fft.fftfreq(size)[:, None]
    frequency_x = np.fft.rfftfreq(size)[None, :]
    radius = np.hypot(frequency_x, frequency_y) * size
    # Mostly large hills, about 2-3 per image, with a small tail for finer detail.
    spectrum = np.exp(-(radius / 3.4) ** 2) + 0.018 * np.exp(-(radius / 9.0) ** 2)
    spectrum[0, 0] = 0
    noise = rng.standard_normal((size, size))
    field = np.fft.irfft2(np.fft.rfft2(noise) * spectrum, s=(size, size))
    return (field - field.mean()) / field.std()


def contour_coverage(field, step, level_every, half_width):
    """Antialiased coverage of the lines, computed per pixel.

    The distance to the nearest contour in height units, divided by the local
    gradient, is the distance in pixels. That keeps the line width constant on
    both steep and flat ground, without tracing any polylines.
    """
    spacing = step * level_every
    gradient_y, gradient_x = np.gradient(field)
    gradient = np.maximum(np.hypot(gradient_x, gradient_y), 1e-5)
    height_distance = np.abs((field / spacing + 0.5) % 1.0 - 0.5) * spacing
    pixel_distance = height_distance / gradient
    coverage = np.clip(half_width + 0.5 - pixel_distance, 0.0, 1.0)
    # Flat tops have an unreliable gradient and would turn into blobs.
    flat = gradient < 3e-4
    coverage[flat] *= gradient[flat] / 3e-4
    return coverage


def attention_mask(size):
    """Quiet behind the clock (upper third), stronger towards the bottom and edges."""
    coordinate = np.linspace(0.0, 1.0, size)
    x, y = np.meshgrid(coordinate, coordinate)
    clock = np.exp(-(((x - 0.5) / 0.26) ** 2 + ((y - 0.36) / 0.17) ** 2))
    return 1.0 - 0.8 * clock


def render(field, theme):
    minor = contour_coverage(field, CONTOUR_STEP, 1, MINOR_WIDTH)
    major = contour_coverage(field, CONTOUR_STEP, MAJOR_EVERY, MAJOR_WIDTH)
    lines = np.maximum(minor * MINOR_OPACITY, major * MAJOR_OPACITY)
    alpha = lines * attention_mask(field.shape[0]) * theme["strength"]

    background = np.array(theme["background"], dtype=np.float64)
    line = np.array(theme["line"], dtype=np.float64)
    image = background + (line - background) * alpha[..., None]

    return Image.fromarray(np.clip(np.rint(image), 0, 255).astype(np.uint8), "RGB")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, default=SEED)
    parser.add_argument("out_dir", type=pathlib.Path)
    args = parser.parse_args()

    args.out_dir.mkdir(parents=True, exist_ok=True)
    field = height_field(SIZE, args.seed)
    for name, theme in THEMES.items():
        path = args.out_dir / f"isoline_wallpaper_{name}.png"
        render(field, theme).save(path, optimize=True)
        print(path, path.stat().st_size // 1024, "KB")


if __name__ == "__main__":
    main()
