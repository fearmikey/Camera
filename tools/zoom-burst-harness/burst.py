#!/usr/bin/env python3
"""Zoom Enhance burst benchmark (tools/zoom-burst-harness; needs NumPy and Pillow).

Simulates what the camera delivers far past a lens, from a sharp photo (the ground truth):
every frame of a handheld burst sees the scene with a small random shift and roll, through a
slightly soft lens, sampled at 1/digital-zoom of the photo's resolution (box pixels: the sensor
crop) behind an RGGB color filter, with sensor noise, demosaiced and rounded to 8 bits. One
frame is smeared by shake and one has a region that moved (a car, a branch), which the merge
has to cope with. The burst is streamed at the crop's own resolution (as the app asks for);
the single photo is frame 0 stretched to the photo size (bicubic), as the camera does today.

Then it compares, against the ground truth:
  single        the stretched frame (today's photo)
  burst         the burst merge (ZoomBurst.cpp) stretched to the photo size (bicubic)
  single+sharp  frame 0 through the merge's own processing (what the merge adds beyond sharpening)
  single+AI     today's Zoom Enhance (the photo -> network input 1/zoom -> 4x -> photo size)
  burst+AI xS   the merge -> Zoom Enhance with the network input at S x the single photo's

  burst.py bench <harness> <model.onnx|x> <out_dir> <photo>... [--zoom 4,6] [--noise day,dim]
               [--frames 8] [--size 1600x1200] [--sharpen 0.6] [--seed 1] [--no-ai]
               [--ai-scales 1,1.5] [--stream native|grid] [--no-bayer]
  burst.py chart <out.png> [WxH]   a synthetic test chart (house numbers, lines, texture)

Prints Markdown tables (PSNR in dB on RGB and SSIM on luma, both after registering each result
to the truth to sub-pixel precision, 16 px border ignored; timings in ms) and writes
<out_dir>/<name>_sheet.png crops for a visual check.
"""
import argparse
import json
import math
import subprocess
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

NOISE = {
    # sigma(v) = sqrt(read^2 + shot * v), 8-bit levels: about 2 levels at mid-grey in daylight,
    # 5 indoors (the ISP's light noise reduction for a merge is about this).
    "day": (1.0, 0.03),
    "dim": (2.5, 0.15),
    "clean": (0.0, 0.0),
}


# ---------------------------------------------------------------------------- image helpers

def write_ppm(path, arr):
    Image.fromarray(arr.astype(np.uint8)).save(path, format="PPM")


def read_ppm(path):
    return np.asarray(Image.open(path).convert("RGB"))


def luma(a):
    a = a.astype(np.float64)
    return 0.299 * a[..., 0] + 0.587 * a[..., 1] + 0.114 * a[..., 2]


def fft_shift(img, dy, dx):
    """img shifted by (dy, dx) pixels (Fourier, sub-pixel), per channel."""
    h, w = img.shape[:2]
    fy = np.fft.fftfreq(h)[:, None]
    fx = np.fft.fftfreq(w)[None, :]
    ramp = np.exp(-2j * np.pi * (fy * dy + fx * dx))
    if img.ndim == 2:
        return np.real(np.fft.ifft2(np.fft.fft2(img) * ramp))
    return np.stack([np.real(np.fft.ifft2(np.fft.fft2(img[..., c]) * ramp)) for c in range(img.shape[2])], -1)


def register(img, truth):
    """img moved onto truth: phase correlation with a parabolic sub-pixel peak, then refined."""
    a, b = luma(truth), luma(img)
    win = np.outer(np.hanning(a.shape[0]), np.hanning(a.shape[1]))
    fa, fb = np.fft.fft2(a * win), np.fft.fft2(b * win)
    r = fa * np.conj(fb)
    r /= np.abs(r) + 1e-9
    c = np.real(np.fft.ifft2(r))
    py, px = np.unravel_index(np.argmax(c), c.shape)

    def sub(cm, c0, cp):
        d = cm - 2 * c0 + cp
        return 0.0 if abs(d) < 1e-12 else 0.5 * (cm - cp) / d

    h, w = c.shape
    dy = py + sub(c[(py - 1) % h, px], c[py, px], c[(py + 1) % h, px])
    dx = px + sub(c[py, (px - 1) % w], c[py, px], c[py, (px + 1) % w])
    dy = dy - h if dy > h / 2 else dy
    dx = dx - w if dx > w / 2 else dx
    # Local refinement on a 0.05 px grid around the estimate (MSE in the inner part).
    best = (dy, dx)
    inner = (slice(24, -24), slice(24, -24))
    best_err = np.mean((fft_shift(b, dy, dx)[inner] - a[inner]) ** 2)
    for step in (0.25, 0.1, 0.05):
        improved = True
        while improved:
            improved = False
            for ddy, ddx in ((step, 0), (-step, 0), (0, step), (0, -step)):
                cand = (best[0] + ddy, best[1] + ddx)
                err = np.mean((fft_shift(b, *cand)[inner] - a[inner]) ** 2)
                if err < best_err:
                    best, best_err, improved = cand, err, True
    return np.clip(fft_shift(img.astype(np.float64), *best), 0, 255), best


def gauss_kernel(sigma=1.5, radius=5):
    x = np.arange(-radius, radius + 1)
    k = np.exp(-x ** 2 / (2 * sigma ** 2))
    return k / k.sum()


def blur(a, k):
    a = np.apply_along_axis(lambda r: np.convolve(r, k, mode="same"), 1, a)
    return np.apply_along_axis(lambda c: np.convolve(c, k, mode="same"), 0, a)


def ssim(a, b):
    """SSIM of two luma images (Wang et al.: Gaussian 11x11, sigma 1.5)."""
    k = gauss_kernel()
    c1, c2 = (0.01 * 255) ** 2, (0.03 * 255) ** 2
    mu_a, mu_b = blur(a, k), blur(b, k)
    saa = blur(a * a, k) - mu_a ** 2
    sbb = blur(b * b, k) - mu_b ** 2
    sab = blur(a * b, k) - mu_a * mu_b
    m = ((2 * mu_a * mu_b + c1) * (2 * sab + c2)) / ((mu_a ** 2 + mu_b ** 2 + c1) * (saa + sbb + c2))
    return float(m[8:-8, 8:-8].mean())


def metrics(img, truth, border=16):
    reg, shift = register(img, truth)
    t = truth.astype(np.float64)[border:-border, border:-border]
    r = reg[border:-border, border:-border]
    mse = np.mean((r - t) ** 2)
    psnr = 10 * math.log10(255 ** 2 / max(mse, 1e-9))
    return psnr, ssim(luma(r), luma(t)), reg


# ---------------------------------------------------------------------------- simulation

def fit(img, w, h):
    """Center crop to w:h, then resize to w x h."""
    sw, sh = img.size
    if sw / sh > w / h:
        cw = round(sh * w / h)
        img = img.crop(((sw - cw) // 2, 0, (sw - cw) // 2 + cw, sh))
    else:
        ch = round(sw * h / w)
        img = img.crop((0, (sh - ch) // 2, sw, (sh - ch) // 2 + ch))
    return img.resize((w, h), Image.LANCZOS) if img.size != (w, h) else img


def grid_for(w, h, zoom, grid_scale=2.0, max_pixels=2_000_000):
    """The app's merge grid (domain/model/ZoomBurst.kt plan)."""
    s = min(1.0, grid_scale / max(zoom, 1.0))
    if w * h * s * s > max_pixels:
        s *= math.sqrt(max_pixels / (w * h * s * s))
        return max(64, int(w * s)), max(64, int(h * s))
    return max(64, round(w * s)), max(64, round(h * s))


def conv5(a, k):
    """a (2-D) convolved with a 5x5 kernel, edges mirrored."""
    p = np.pad(a, 2, mode="reflect")
    out = np.zeros_like(a)
    for dy in range(5):
        for dx in range(5):
            if k[dy][dx]:
                out += k[dy][dx] * p[dy:dy + a.shape[0], dx:dx + a.shape[1]]
    return out


# Malvar-He-Cutler demosaicing (gradient-corrected bilinear, the usual stand-in for an ISP's).
_G_AT_RB = [[0, 0, -1, 0, 0], [0, 0, 2, 0, 0], [-1, 2, 4, 2, -1], [0, 0, 2, 0, 0], [0, 0, -1, 0, 0]]
_RB_AT_G_ROW = [[0, 0, .5, 0, 0], [0, -1, 0, -1, 0], [-1, 4, 5, 4, -1], [0, -1, 0, -1, 0], [0, 0, .5, 0, 0]]
_RB_AT_G_COL = [list(r) for r in zip(*_RB_AT_G_ROW)]
_RB_AT_BR = [[0, 0, -1.5, 0, 0], [0, 2, 0, 2, 0], [-1.5, 0, 6, 0, -1.5], [0, 2, 0, 2, 0], [0, 0, -1.5, 0, 0]]


def mosaic(rgb):
    """RGGB Bayer samples of an RGB image (float)."""
    raw = np.empty(rgb.shape[:2])
    raw[0::2, 0::2] = rgb[0::2, 0::2, 0]
    raw[0::2, 1::2] = rgb[0::2, 1::2, 1]
    raw[1::2, 0::2] = rgb[1::2, 0::2, 1]
    raw[1::2, 1::2] = rgb[1::2, 1::2, 2]
    return raw


def demosaic(raw):
    h, w = raw.shape
    yy, xx = np.mgrid[0:h, 0:w]
    r_site = (yy % 2 == 0) & (xx % 2 == 0)
    b_site = (yy % 2 == 1) & (xx % 2 == 1)
    g_r_row = (yy % 2 == 0) & (xx % 2 == 1)  # green in a red row
    g_b_row = (yy % 2 == 1) & (xx % 2 == 0)
    g_at = conv5(raw, _G_AT_RB) / 8
    row = conv5(raw, _RB_AT_G_ROW) / 8
    col = conv5(raw, _RB_AT_G_COL) / 8
    diag = conv5(raw, _RB_AT_BR) / 8
    g = np.where(r_site | b_site, g_at, raw)
    r = np.where(r_site, raw, np.where(g_r_row, row, np.where(g_b_row, col, diag)))
    b = np.where(b_site, raw, np.where(g_b_row, row, np.where(g_r_row, col, diag)))
    return np.stack([r, g, b], -1)


def simulate(truth, zoom, noise, frames, seed, out_dir, stream="native", bayer=True):
    """Writes the burst (stream frames at the merge grid size) and the single photo."""
    rng = np.random.default_rng(seed)
    w, h = truth.size
    lw, lh = round(w / zoom), round(h / zoom)
    gw, gh = grid_for(w, h, zoom)
    read, shot = NOISE[noise]
    out_dir.mkdir(parents=True, exist_ok=True)
    paths = []
    single = None
    cx, cy = w / 2, h / 2
    for k in range(frames):
        if k == 0:
            dx = dy = angle = 0.0
        else:
            # Hand tremor: up to 3 sensor pixels between frames, a little roll.
            dx, dy = rng.uniform(-3, 3, 2) * zoom
            angle = rng.uniform(-0.05, 0.05)
        a = math.radians(angle)
        ca, sa = math.cos(a), math.sin(a)
        # Inverse affine (output -> input) for PIL: rotate about the center, then shift.
        coeffs = (ca, sa, cx - ca * cx - sa * cy + dx, -sa, ca, cy + sa * cx - ca * cy + dy)
        view = truth.transform((w, h), Image.AFFINE, coeffs, resample=Image.BICUBIC)
        # A slightly soft lens (about half a sensor pixel).
        view = view.filter(ImageFilter.GaussianBlur(0.4 * zoom))
        if k == 3 and frames > 4:
            # Shaken during the exposure: a 2-pixel smear (the merge should leave it out).
            arr = np.asarray(view).astype(np.float64)
            n = max(2, round(2 * zoom))
            arr = sum(np.roll(arr, (i, i // 2), axis=(1, 0)) for i in range(n)) / n
            view = Image.fromarray(arr.astype(np.uint8))
        if k == 5 and frames > 5:
            # Something moved: a block of the frame 4 sensor pixels to the side.
            bw, bh = w // 5, h // 5
            box = (w // 6, h // 2, w // 6 + bw, h // 2 + bh)
            view.paste(view.crop(box), (box[0] + round(4 * zoom), box[1]))
        sensor = np.asarray(view.resize((lw, lh), Image.BOX)).astype(np.float64)
        if bayer:
            # One color per pixel (RGGB), noise on the raw samples, then demosaiced like an ISP.
            raw = mosaic(sensor)
            raw = raw + rng.normal(0, 1, raw.shape) * np.sqrt(read ** 2 + shot * np.clip(raw, 0, None))
            sensor = demosaic(raw)
        else:
            sigma = np.sqrt(read ** 2 + shot * sensor)
            sensor = sensor + rng.normal(0, 1, sensor.shape) * sigma
        sensor = np.clip(np.round(sensor), 0, 255).astype(np.uint8)
        crop = Image.fromarray(sensor)
        if k == 0:
            single = np.asarray(crop.resize((w, h), Image.BICUBIC))
        path = out_dir / f"frame{k}.ppm"
        # native: the camera streams the crop at its own resolution (what the app asks for);
        # grid: the ISP stretches it to the merge grid.
        write_ppm(path, sensor if stream == "native" else np.asarray(crop.resize((gw, gh), Image.BICUBIC)))
        paths.append(path)
    return paths, single, (lw, lh), (gw, gh)


# ---------------------------------------------------------------------------- benchmark

def run(cmd):
    r = subprocess.run([str(c) for c in cmd], capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit(f"{cmd[0]} failed: {r.stderr}")
    return r.stdout.strip()


def ms(text, key):
    import re
    m = re.search(key + r" ([0-9.]+) ms", text)
    return float(m.group(1)) if m else float("nan")


def bench(args):
    out = Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    w, h = (int(v) for v in args.size.lower().split("x"))
    rows = []
    for photo in args.photos:
        name = Path(photo).stem
        src = Image.open(photo).convert("RGB")
        pw, ph = (w, h) if src.width >= src.height else (h, w)
        if src.width < pw or src.height < ph:
            pw, ph = src.width - src.width % 4, src.height - src.height % 4
        truth = fit(src, pw, ph)
        truth_arr = np.asarray(truth)
        for zoom in args.zoom:
            for noise in args.noise:
                tag = f"{name}_z{zoom:g}_{noise}"
                d = out / tag
                frames, single, (lw, lh), (gw, gh) = simulate(truth, zoom, noise, args.frames, args.seed, d, args.stream, not args.no_bayer)
                write_ppm(d / "single.ppm", single)
                results = {"single": single}
                times = {}
                merge_out = run([args.harness, "merge", d / "burst.ppm", gw, gh, 1.0, args.sharpen, *frames])
                times["merge"] = ms(merge_out, "total")
                merged_info = merge_out.split(";")[0].replace("merge: ", "")
                burst = read_ppm(d / "burst.ppm")
                results["burst"] = np.asarray(Image.fromarray(burst).resize((pw, ph), Image.BICUBIC))
                # The same processing on one frame (frame 0 eight times): what the merge adds
                # beyond its sharpening.
                run([args.harness, "merge", d / "single_sharp.ppm", gw, gh, 1.0, args.sharpen, *([frames[0]] * len(frames))])
                results["single+sharp"] = np.asarray(
                    Image.fromarray(read_ppm(d / "single_sharp.ppm")).resize((pw, ph), Image.BICUBIC))
                denoise = {"day": 0.25, "dim": 0.85, "clean": 0.25}[noise]
                # The merge has about frames x less noise variance: Auto denoise would follow the
                # lower effective ISO (ZoomEnhance.autoDenoise of ISO / merged frames).
                burst_denoise = {"day": 0.25, "dim": 0.5, "clean": 0.25}[noise]
                o = None if args.no_ai else run([args.harness, "enhance", args.model, d / "single.ppm", lw, lh, pw, ph, denoise, d / "single_ai.ppm"])
                if o is not None:
                    times["single+AI"] = ms(o, "total")
                    results["single+AI"] = read_ppm(d / "single_ai.ppm")
                for s in ([] if args.no_ai else args.ai_scales):
                    iw, ih = min(gw, round(lw * s)), min(gh, round(lh * s))
                    key = f"burst+AI x{s:g}"
                    o = run([args.harness, "enhance", args.model, d / "burst.ppm", iw, ih, pw, ph, burst_denoise,
                             d / f"burst_ai_{s:g}.ppm"])
                    times[key] = ms(o, "total")
                    results[key] = read_ppm(d / f"burst_ai_{s:g}.ppm")
                scores = {}
                regs = {}
                for key, img in results.items():
                    p, s_, reg = metrics(img, truth_arr)
                    scores[key] = (p, s_)
                    regs[key] = reg
                rows.append({"case": tag, "merged": merged_info, "scores": scores, "times": times,
                             "input": f"{lw}x{lh}", "grid": f"{gw}x{gh}"})
                sheet(out / f"{tag}_sheet.png", truth_arr, regs)
                print(f"{tag}: {merged_info}", file=sys.stderr)
    keys = list(rows[0]["scores"].keys())
    print("| case | " + " | ".join(keys) + " |")
    print("|---|" + "---|" * len(keys))
    for r in rows:
        print(f"| {r['case']} | " + " | ".join(f"{r['scores'][k][0]:.2f} / {r['scores'][k][1]:.3f}" for k in keys) + " |")
    print()
    print("| case | input | grid | merge ms | " + " | ".join(k for k in keys if k in rows[0]["times"]) + " |")
    tk = [k for k in keys if k in rows[0]["times"]]
    print("|---|---|---|---|" + "---|" * len(tk))
    for r in rows:
        print(f"| {r['case']} | {r['input']} | {r['grid']} | {r['times']['merge']:.0f} | "
              + " | ".join(f"{r['times'][k]:.0f}" for k in tk) + " |")
    # Means per method.
    print()
    for k in keys:
        ps = [r["scores"][k][0] for r in rows]
        ss = [r["scores"][k][1] for r in rows]
        print(f"mean {k}: PSNR {np.mean(ps):.2f} dB, SSIM {np.mean(ss):.3f}")
    (out / "results.json").write_text(json.dumps(rows, indent=1))


def sheet(path, truth, regs, crop=256):
    """1:1 crops (most detailed region of the truth): truth, then each result."""
    t = luma(truth)
    gy, gx = np.gradient(t)
    e = np.hypot(gx, gy)
    h, w = t.shape
    best, pos = -1, (0, 0)
    step = crop // 2
    for y in range(16, h - crop - 16, step):
        for x in range(16, w - crop - 16, step):
            v = e[y:y + crop, x:x + crop].mean()
            if v > best:
                best, pos = v, (y, x)
    y, x = pos
    tiles = [("truth", truth)] + list(regs.items())
    tile = 2 * crop
    canvas = Image.new("RGB", (tile * len(tiles), tile + 20), "white")
    draw = ImageDraw.Draw(canvas)
    for i, (label, img) in enumerate(tiles):
        c = Image.fromarray(np.asarray(img)[y:y + crop, x:x + crop].astype(np.uint8)).resize((tile, tile), Image.NEAREST)
        canvas.paste(c, (i * tile, 20))
        draw.text((i * tile + 4, 4), label, fill="black")
    canvas.save(path)


def chart(path, size):
    """House numbers, an ornament-like pattern, fine lines and texture on a sharp chart."""
    w, h = size
    img = Image.new("RGB", (w, h), (200, 196, 186))
    draw = ImageDraw.Draw(img)
    rng = np.random.default_rng(7)
    # Grass-like texture in the lower third.
    tex = rng.normal(0, 1, (h // 3, w))
    tex = np.clip(90 + 40 * tex, 0, 255).astype(np.uint8)
    green = np.stack([tex * 0.5, tex, tex * 0.35], -1).astype(np.uint8)
    img.paste(Image.fromarray(green).filter(ImageFilter.GaussianBlur(0.7)), (0, h - h // 3))
    font = None
    for f in ("DejaVuSans-Bold.ttf", "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"):
        try:
            font = ImageFont.truetype(f, h // 6)
            break
        except OSError:
            pass
    font = font or ImageFont.load_default()
    draw.rectangle((w // 20, h // 12, w // 2, h // 3), fill=(30, 30, 30))
    draw.text((w // 20 + h // 30, h // 12), "212", font=font, fill=(235, 225, 200))
    for size_div in (12, 18, 26, 36):
        try:
            f2 = ImageFont.truetype(getattr(font, "path", "DejaVuSans-Bold.ttf"), h // size_div)
        except OSError:
            f2 = font
        draw.text((w // 20, h // 3 + h // 40 + (36 - size_div) * h // 160), "212 Mailbox Lane", font=f2, fill=(20, 20, 20))
    # Fine line groups (a resolution chart's wedges) and a scroll ornament.
    for i, pitch in enumerate((2, 3, 4, 6, 8)):
        x0 = w // 2 + w // 20 + i * w // 11
        for k in range(0, h // 4, pitch * 2):
            draw.rectangle((x0, h // 12 + k, x0 + w // 14, h // 12 + k + pitch - 1), fill=(10, 10, 10))
    cx, cy = 3 * w // 4, h // 2
    for r in range(4, h // 6, 6):
        draw.arc((cx - r, cy - r, cx + r, cy + r), start=(r * 7) % 360, end=(r * 7) % 360 + 250, fill=(40, 30, 20), width=2)
    img.save(path)


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("bench")
    b.add_argument("harness")
    b.add_argument("model")
    b.add_argument("out_dir")
    b.add_argument("photos", nargs="+")
    b.add_argument("--zoom", type=lambda s: [float(v) for v in s.split(",")], default=[4.0, 6.0])
    b.add_argument("--noise", type=lambda s: s.split(","), default=["day", "dim"])
    b.add_argument("--frames", type=int, default=8)
    b.add_argument("--size", default="1600x1200")
    b.add_argument("--sharpen", type=float, default=0.6)
    b.add_argument("--seed", type=int, default=1)
    b.add_argument("--no-ai", action="store_true", help="skip Zoom Enhance (merge only)")
    b.add_argument("--stream", choices=["native", "grid"], default="native")
    b.add_argument("--no-bayer", action="store_true", help="full-color sensor pixels (no demosaicing)")
    b.add_argument("--ai-scales", type=lambda s: [float(v) for v in s.split(",")], default=[1.0, 1.5, 2.0])
    c = sub.add_parser("chart")
    c.add_argument("out")
    c.add_argument("size", nargs="?", default="1600x1200")
    a = p.parse_args()
    if a.cmd == "bench":
        bench(a)
    else:
        chart(a.out, tuple(int(v) for v in a.size.lower().split("x")))


if __name__ == "__main__":
    main()
