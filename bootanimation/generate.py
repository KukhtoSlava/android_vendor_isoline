#!/usr/bin/env python3
#
# Copyright (C) 2026 The Isoline Project
# SPDX-License-Identifier: Apache-2.0
#
"""Isoline boot animation generator.

Isolines (contour lines of a small two-peaked terrain) on a near-black background, in the
Isoline palette's two accents: the lines alternate pink and lime, and a light sweep goes
round over them. Three parts, as bootanimation plays them (frameworks/base/cmds/bootanimation/
FORMAT.md):

  part0  intro, once: the lines draw outwards from the summit, the wordmark fades in;
  part1  loop until boot completes: the lines flow outwards and the light sweep turns
         (seamless: two line spacings, so the alternating colours line up again, and one
         full turn per loop);
  part2  outro, once, after boot completes: the lines sink and fade.

The frames are square and only cover the drawing; desc.txt gives the background colour
for the rest of the screen, and bootanimation scales the frames to the size in its first
line. Output, next to this script: bootanimation-<hash>.zip (stored, as bootanimation
needs; fixed dates, so the same frames give the same file) and bootanimation.mk, which
points TARGET_BOOTANIMATION at it. Lineage's bootanimation.zip module copies that file
without declaring it as an input: the name changes with the content, so the copy command
changes and an incremental build picks up a new animation.

Usage: generate.py [--preview DIR]   (--preview also writes a few PNGs and a GIF)

Needs numpy and Pillow, and the Google Sans Flex font from external/google-fonts.
"""

import argparse
import fcntl
import glob
import hashlib
import io
import math
import os
import zipfile

import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

HERE = os.path.dirname(os.path.abspath(__file__))
TOP = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
FONT = os.path.join(TOP, "external/google-fonts/google-sans-flex/GoogleSansFlex-Regular.ttf")

# Frames are rendered at RENDER px and drawn by bootanimation at DRAW px (a square in the
# middle of the 1080 px wide screen); 720 keeps the zip small, the lines stay smooth.
RENDER = 720
DRAW = 1080
FPS = 30
INTRO_FRAMES = 54     # 1.8 s
# The loop is played to its end once boot completes ("c" part), before the outro: kept
# short so the end of boot is not held up.
LOOP_FRAMES = 64      # 2.1 s per turn
OUTRO_FRAMES = 15     # 0.5 s

BACKGROUND = (0x0D, 0x0A, 0x0C)
LIME = np.array([0xC4, 0xF9, 0x4F], dtype=np.float32)   # system_primary_dark
PINK = np.array([0xFF, 0x4F, 0x9A], dtype=np.float32)   # a bright Isoline magenta
LEVELS = 12           # contour lines from the foot to the summit
LINE_PX = 2.2         # line width (render px)

# ---- the terrain ----

_Y, _X = np.mgrid[0:RENDER, 0:RENDER].astype(np.float32)
_U = (_X - RENDER / 2) / (RENDER / 2)        # -1 .. 1
_V = (_Y - RENDER / 2) / (RENDER / 2)
_R = np.sqrt(_U * _U + _V * _V)
_ANGLE = np.arctan2(_V, _U)


def _terrain():
    """A main hill slightly off centre, two smaller ones and some gentle relief."""
    def hill(cx, cy, s, h):
        return h * np.exp(-((_U - cx) ** 2 + (_V - cy) ** 2) / (2 * s * s))

    f = hill(-0.30, -0.20, 0.19, 1.0)
    f += hill(0.28, 0.16, 0.18, 0.86)
    f += hill(-0.05, 0.02, 0.32, 0.38)    # the ridge between them
    f += hill(0.02, 0.42, 0.14, 0.22)
    f += 0.045 * np.sin(3.1 * _U + 1.3) * np.cos(2.7 * _V - 0.4)
    f += 0.030 * np.sin(5.3 * _V + 2.1 * _U)
    # Fades to zero at the edge of the square: no line is cut off by it.
    f *= np.clip(1.25 - _R, 0, 1) ** 1.6
    return (f - f.min()) / (f.max() - f.min())


FIELD = _terrain()
GRAD = np.hypot(*np.gradient(FIELD * LEVELS))   # level units per px


def _lines(phase):
    """Antialiased contour lines of FIELD*LEVELS + phase, width LINE_PX: alpha and the
    fractional height of each pixel's line (0 foot .. 1 summit)."""
    v = FIELD * LEVELS + phase
    frac = v - np.floor(v)
    dist = np.minimum(frac, 1 - frac) / np.maximum(GRAD, 1e-4)   # px to the nearest line
    alpha = np.clip(1.0 - (dist - LINE_PX / 2) / 1.0, 0.0, 1.0)
    # The lowest lines fade out towards the foot (the flat outskirts' small relief would
    # break them into stray arcs), and no dot at the summits.
    foot = np.clip((FIELD - 0.10) / 0.12, 0, 1)
    alpha *= foot * foot * (3 - 2 * foot) * np.clip((0.985 - FIELD) * 40, 0, 1)
    index = np.round(v)
    return alpha, np.clip(index / LEVELS, 0, 1), index


def _colour(index, sweep_phase, sweep_amount):
    """Lines alternate pink and lime (no muddy mix of the two); a light sweep going round
    brightens one side and dims the other."""
    lime = (np.mod(index, 2) == 0)[..., None]
    rgb = np.where(lime, LIME[None, None, :], PINK[None, None, :])
    sweep = 0.5 + 0.5 * np.cos(_ANGLE - sweep_phase)
    gain = 1.0 - sweep_amount + sweep_amount * (0.45 + 0.75 * sweep)
    return rgb * gain[..., None]


def _wordmark():
    """'isoline' in Google Sans Flex, lime to pink, as an RGBA image of the frame's size."""
    img = Image.new("L", (RENDER, RENDER), 0)
    font = ImageFont.truetype(FONT, int(RENDER * 0.085))
    # Axes in order: optical size, width, weight, grade, roundness, slant; all at their
    # defaults except the weight.
    axes = [a["default"] for a in font.get_variation_axes()]
    for i, a in enumerate(font.get_variation_axes()):
        if a["name"] == b"Weight":
            axes[i] = 420
    font.set_variation_by_axes(axes)
    d = ImageDraw.Draw(img)
    text = "isoline"
    w = d.textlength(text, font=font)
    y = int(RENDER * 0.86)
    d.text(((RENDER - w) / 2, y), text, font=font, fill=255, anchor="la")
    mask = np.asarray(img, dtype=np.float32) / 255.0
    t = np.clip((_X - (RENDER - w) / 2) / max(w, 1), 0, 1)
    rgb = LIME[None, None, :] * (1 - t[..., None]) + PINK[None, None, :] * t[..., None]
    return rgb, mask


WORD_RGB, WORD_MASK = _wordmark()


def _compose(alpha, rgb, word_alpha):
    """Lines with a soft glow, the wordmark, on the background."""
    bg = np.array(BACKGROUND, dtype=np.float32)[None, None, :]
    lines = rgb * alpha[..., None]
    glow_src = Image.fromarray(np.clip(lines, 0, 255).astype(np.uint8))
    glow = np.asarray(glow_src.filter(ImageFilter.GaussianBlur(6)), dtype=np.float32)
    out = bg * (1 - alpha[..., None]) + lines + glow * 0.55
    wa = WORD_MASK * word_alpha
    out = out * (1 - wa[..., None]) + WORD_RGB * wa[..., None]
    return np.clip(out, 0, 255).astype(np.uint8)


def ease_out(t):
    return 1 - (1 - t) ** 3


def frame_intro(i):
    t = i / (INTRO_FRAMES - 1)
    alpha, height, index = _lines(0.0)
    # The lines appear from the summits down: a level shows once the reveal passed it.
    reveal = ease_out(min(1.0, t / 0.8)) * 1.15
    show = np.clip((reveal - (1 - height)) * 6, 0, 1)
    alpha = alpha * show
    rgb = _colour(index, 0.0, 0.0)
    word = np.clip((t - 0.55) / 0.45, 0, 1)
    return _compose(alpha, rgb, ease_out(word))


def frame_loop(i):
    t = i / LOOP_FRAMES                 # 0 .. 1, frame LOOP_FRAMES would equal frame 0
    # Two spacings outwards per loop: the alternating colours line up again. The line
    # indices move with the lines, so a line keeps its colour as it flows.
    alpha, height, index = _lines(-2 * t)
    rgb = _colour(index + 0, 2 * math.pi * t, 0.6)
    return _compose(alpha, rgb, 1.0)


def frame_outro(i):
    t = (i + 1) / OUTRO_FRAMES
    alpha, height, index = _lines(0.0)
    sink = np.clip(((1 - height) - (1 - ease_out(t)) * 1.1) * 6, 0, 1)
    # Down to the background on the last frame: nothing disappears abruptly when
    # bootanimation lets go of the screen.
    alpha = alpha * (1 - sink) * (1 - t)
    rgb = _colour(index, 0.0, 0.6)
    return _compose(alpha, rgb, 1 - ease_out(t))


def _png(arr):
    # 64 colours: no visible banding (thin lines, a soft glow), half the size of 256.
    img = Image.fromarray(arr, "RGB").quantize(colors=64, method=Image.Quantize.MEDIANCUT,
                                                 dither=Image.Dither.NONE)
    buf = io.BytesIO()
    img.save(buf, "PNG", optimize=True)
    return buf.getvalue()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--preview", help="also write sample PNGs and a GIF here")
    args = ap.parse_args()

    parts = [
        ("part0", INTRO_FRAMES, frame_intro),
        ("part1", LOOP_FRAMES, frame_loop),
        ("part2", OUTRO_FRAMES, frame_outro),
    ]
    bg = "%02X%02X%02X" % BACKGROUND
    desc = (f"{DRAW} {DRAW} {FPS}\n"
            f"c 1 0 part0 #{bg}\n"
            f"c 0 0 part1 #{bg}\n"
            f"c 1 0 part2 #{bg}\n")
    out = os.path.join(HERE, f"bootanimation.zip.{os.getpid()}.tmp")
    previews = []
    def put(z, name, data):
        # A fixed date: the same frames give the same zip.
        info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_STORED
        z.writestr(info, data)

    with zipfile.ZipFile(out, "w", zipfile.ZIP_STORED) as z:
        put(z, "desc.txt", desc)
        for name, count, render in parts:
            for i in range(count):
                arr = render(i)
                put(z, f"{name}/{i:05d}.png", _png(arr))
                if args.preview and (i % 6 == 0):
                    previews.append(Image.fromarray(arr).resize((300, 300)))
            print(f"{name}: {count} frames")

    with open(out, "rb") as f:
        digest = hashlib.sha256(f.read()).hexdigest()[:8]
    name = f"bootanimation-{digest}.zip"
    final = os.path.join(HERE, name)
    # In an order that never leaves bootanimation.mk pointing at a missing file: the new
    # zip in place, then the makefile (atomically), then the old zips. Serialised: two
    # runs at once must not delete each other's zip.
    # The lock sits next to the outputs, so every run shares it whatever its TMPDIR.
    lock_path = os.path.join(HERE, ".generate.lock")
    with open(lock_path, "w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        os.replace(out, final)
        mk = os.path.join(HERE, "bootanimation.mk")
        with open(mk + ".tmp", "w") as f:
            f.write("# Generated by generate.py: the current boot animation (see its "
                    "docstring).\n"
                    f"TARGET_BOOTANIMATION := vendor/isoline/bootanimation/{name}\n")
        os.replace(mk + ".tmp", mk)
        for old in glob.glob(os.path.join(HERE, "bootanimation-*.zip")):
            if os.path.abspath(old) != os.path.abspath(final):
                os.remove(old)
        print(f"{final}: {os.path.getsize(final) / 1e6:.1f} MB")

    if args.preview:
        os.makedirs(args.preview, exist_ok=True)
        previews[0].save(os.path.join(args.preview, "preview.gif"), save_all=True,
                         append_images=previews[1:], duration=200, loop=0)
        for name, idx, render in (("intro_end", INTRO_FRAMES - 1, frame_intro),
                                  ("loop_mid", LOOP_FRAMES // 2, frame_loop)):
            Image.fromarray(render(idx)).save(os.path.join(args.preview, name + ".png"))


if __name__ == "__main__":
    main()
