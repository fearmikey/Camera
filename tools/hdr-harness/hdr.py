#!/usr/bin/env python3
"""Helpers for tools/hdr-harness (needs Pillow and NumPy).

  hdr.py ppm <out_dir> <WxH|keep> <frame.jpg> [...]   frames -> out_dir/frame<i>.ppm (resized)
  hdr.py synth <out_dir> <WxH> <photo.jpg> [noise]    a synthetic -2/0/+2 EV handheld bracket
                                                      (noise: sensor noise of the 0 EV frame,
                                                      default 0.002; 0 for clean frames)
  hdr.py compare <mertens.ppm> <fast.ppm> <sheet.jpg> difference stats + a side-by-side crop
"""
import sys
from pathlib import Path

import numpy as np
from PIL import Image


def _size(arg, im):
    if arg == "keep":
        return im.size
    w, h = (int(v) for v in arg.lower().split("x"))
    return w, h


def ppm(out_dir, size, frames):
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    for i, f in enumerate(frames):
        im = Image.open(f).convert("RGB")
        im = im.resize(_size(size, im), Image.LANCZOS) if _size(size, im) != im.size else im
        im.save(out / f"frame{i}.ppm")
    print(f"{len(frames)} frames -> {out} ({im.size[0]}x{im.size[1]})")


def synth(out_dir, size, photo, noise=0.002):
    """A scene with more range than one frame holds, shot at -2/0/+2 EV with small hand shifts."""
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    im = Image.open(photo).convert("RGB")
    w, h = _size(size, im)
    # Crop to the target aspect ratio, then resize.
    sw, sh = im.size
    if sw / sh > w / h:
        cw = int(sh * w / h)
        im = im.crop(((sw - cw) // 2, 0, (sw - cw) // 2 + cw, sh))
    else:
        ch = int(sw * h / w)
        im = im.crop((0, (sh - ch) // 2, sw, (sh - ch) // 2 + ch))
    im = im.resize((w, h), Image.LANCZOS)
    srgb = np.asarray(im).astype(np.float32) / 255.0
    lin = np.where(srgb <= 0.04045, srgb / 12.92, ((srgb + 0.055) / 1.055) ** 2.4)
    # Brights pushed far above white and darks down: about 4 stops more range than the photo.
    luma = lin @ np.array([0.2126, 0.7152, 0.0722], dtype=np.float32)
    gain = 0.25 + 15.75 * np.clip(luma, 0, 1) ** 2
    scene = lin * gain[..., None]
    rng = np.random.default_rng(7)
    shifts = [(3, -2), (0, 0), (-2, 4)]  # whole-pixel hand movement between frames
    for i, (ev, (dx, dy)) in enumerate(zip((-2, 0, 2), shifts)):
        x = np.clip(scene * (2.0 ** ev) * 0.5, 0, 1)
        x = np.roll(x, (dy, dx), axis=(0, 1))
        x = x + rng.normal(0, noise * (2.0 ** max(0, -ev)), x.shape).astype(np.float32)  # sensor noise
        x = np.clip(x, 0, 1)
        enc = np.where(x <= 0.0031308, 12.92 * x, 1.055 * x ** (1 / 2.4) - 0.055)
        Image.fromarray((enc * 255 + 0.5).astype(np.uint8)).save(out / f"frame{i}.ppm")
    print(f"synthetic bracket -> {out} ({w}x{h})")


def compare(a_path, b_path, sheet):
    a = np.asarray(Image.open(a_path).convert("RGB")).astype(np.float32)
    b = np.asarray(Image.open(b_path).convert("RGB")).astype(np.float32)
    d = np.abs(a - b)
    mse = float(np.mean((a - b) ** 2))
    psnr = 10 * np.log10(255.0 ** 2 / mse) if mse > 0 else float("inf")
    luma = np.array([0.299, 0.587, 0.114], dtype=np.float32)
    mean_l = (a @ luma).mean(), (b @ luma).mean()
    print(f"mean abs diff {d.mean():.2f}/255, p99 {np.percentile(d, 99):.0f}/255, max {d.max():.0f}/255, "
          f"PSNR {psnr:.1f} dB, mean luma {mean_l[0]:.1f} vs {mean_l[1]:.1f}")
    # Side by side: Mertens | fast | difference x8, on a 1:1 crop around the most different area.
    h, w, _ = a.shape
    c = 512
    dm = d.mean(axis=2)
    k = 64
    blocks = dm[: h // k * k, : w // k * k].reshape(h // k, k, w // k, k).mean(axis=(1, 3))
    by, bx = np.unravel_index(np.argmax(blocks), blocks.shape)
    y0 = int(np.clip(by * k + k // 2 - c // 2, 0, max(0, h - c)))
    x0 = int(np.clip(bx * k + k // 2 - c // 2, 0, max(0, w - c)))
    crop = lambda m: m[y0:y0 + c, x0:x0 + c]
    row = np.concatenate([crop(a), crop(b), np.clip(crop(d) * 8, 0, 255)], axis=1).astype(np.uint8)
    Image.fromarray(row).save(sheet, quality=92)
    print(f"sheet {sheet}: crop at ({x0}, {y0}), Mertens | fast | difference x8")


if __name__ == "__main__":
    cmd, args = sys.argv[1], sys.argv[2:]
    if cmd == "ppm":
        ppm(args[0], args[1], args[2:])
    elif cmd == "synth":
        synth(args[0], args[1], args[2], *(float(a) for a in args[3:4]))
    elif cmd == "compare":
        compare(*args)
    else:
        sys.exit(__doc__)
