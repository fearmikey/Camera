#!/usr/bin/env python3
"""Zoom Enhance quality check on simulated digital zoom (see README.md).

For every crop of every photo in photos/: truth = the crop; input = the truth shrunk 4x, a
little blur, sensor-like noise and JPEG (what the network sees at 4x digital zoom); the harness
upscales it with zoom::enhance; the result is scored against the truth:
  psnr   luma PSNR (dB, higher = closer; GAN upscalers score lower than a blur here)
  lpips  LPIPS AlexNet distance (lower = looks more alike); only when torch is installed
  halo   mean distance (8-bit) by which the result leaves the truth's local 5x5 range: rims
  tex    fine-detail energy relative to the truth (1 = same, below 1 = smoothed/painted)

Each noise level is run with the denoise strength the app picked before and the one it picks
now (ZoomEnhance.autoDenoise), the old ones without the halo limiter.
  usage: quality.py <harness binary> <photos dir> <out dir>
"""
import io
import os
import subprocess
import sys

import numpy as np
from PIL import Image

ZOOM = 4
CROP = (768, 576)
# (noise sigma of the shrunk input in 8-bit units, ISO tier, old denoise, new denoise)
LEVELS = [(3, 'ISO <= 200', 0.25, 0.05), (6, 'ISO <= 800', 0.5, 0.25), (12, 'ISO > 800', 0.85, 0.5)]


def gaussian(a, sigma):
    r = int(3 * sigma + 0.5)
    k = np.exp(-0.5 * (np.arange(-r, r + 1) / sigma) ** 2)
    k /= k.sum()
    pad = [(r, r), (r, r)] + [(0, 0)] * (a.ndim - 2)
    p = np.pad(a, pad, mode='reflect')
    p = np.apply_along_axis(lambda v: np.convolve(v, k, 'valid'), 0, p)
    return np.apply_along_axis(lambda v: np.convolve(v, k, 'valid'), 1, p)


def local(a, size, fn):
    r = size // 2
    p = np.pad(a, r, mode='edge')
    h, w = a.shape
    stack = [p[dy:dy + h, dx:dx + w] for dy in range(size) for dx in range(size)]
    return fn(np.stack(stack), axis=0)


def luma(a):
    a = a.astype(np.float64)
    return a[..., 0] * 0.299 + a[..., 1] * 0.587 + a[..., 2] * 0.114


def crops(photo):
    im = Image.open(photo).convert('RGB')
    spec = photo + '.crops'
    points = [(0.5, 0.5)]
    if os.path.exists(spec):
        points = [tuple(float(v) for v in line.split(',')) for line in open(spec) if line.strip()]
    for fx, fy in points:
        w, h = CROP
        x = min(max(0, int(fx * im.width) - w // 2), im.width - w)
        y = min(max(0, int(fy * im.height) - h // 2), im.height - h)
        yield '%s@%.2f,%.2f' % (os.path.basename(photo), fx, fy), np.asarray(im.crop((x, y, x + w, y + h)))


def degrade(truth, sigma, seed=0):
    h, w = truth.shape[:2]
    small = np.asarray(Image.fromarray(truth).resize((w // ZOOM, h // ZOOM), Image.BOX)).astype(np.float64)
    small = gaussian(small, 0.5) + np.random.default_rng(seed).normal(0, sigma, small.shape)
    buf = io.BytesIO()
    Image.fromarray(np.clip(small, 0, 255).round().astype(np.uint8)).save(buf, 'JPEG', quality=92)
    return np.asarray(Image.open(buf).convert('RGB'))


def lpips_model():
    try:
        sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
        from lpips_alex import Lpips
        return Lpips()
    except Exception as e:  # torch missing or no weights
        print('(no LPIPS: %s)' % e)
        return None


def score(res, truth, model):
    a, b = luma(res), luma(truth)
    psnr = 10 * np.log10(255 ** 2 / np.mean((a - b) ** 2))
    lo, hi = local(b, 5, np.min), local(b, 5, np.max)
    halo = np.mean(np.maximum(lo - a, 0) + np.maximum(a - hi, 0))
    hf = lambda z: np.std(z - gaussian(z, 2))
    out = dict(psnr=psnr, halo=halo, tex=hf(a) / hf(b))
    if model:
        out['lpips'] = model(res, truth)
    return out


def enhance(harness, inp, size, denoise, limiter, work):
    src, dst = os.path.join(work, 'in.ppm'), os.path.join(work, 'out.ppm')
    Image.fromarray(inp).save(src)
    args = [harness, 'enhance', src, dst, str(inp.shape[1]), str(inp.shape[0]), str(denoise), str(size[0]), str(size[1])]
    if not limiter:
        args.append('--no-limiter')
    subprocess.run(args, check=True, stdout=subprocess.DEVNULL)
    return np.asarray(Image.open(dst).convert('RGB'))


def main():
    harness, photos, out = sys.argv[1:4]
    os.makedirs(out, exist_ok=True)
    files = sorted(os.path.join(photos, f) for f in os.listdir(photos) if f.lower().endswith(('.jpg', '.jpeg', '.png')))
    if not files:
        print('No photos in %s: nothing to score' % photos)
        return
    model = lpips_model()
    keys = ['psnr', 'lpips', 'halo', 'tex'] if model else ['psnr', 'halo', 'tex']
    for sigma, tier, old, new in LEVELS:
        rows = {'bicubic': [], 'before (denoise %.2f)' % old: [], 'after (denoise %.2f + limiter)' % new: []}
        for photo in files:
            for name, truth in crops(photo):
                inp = degrade(truth, sigma)
                size = (truth.shape[1], truth.shape[0])
                bic = np.asarray(Image.fromarray(inp).resize(size, Image.BICUBIC))
                before = enhance(harness, inp, size, old, False, out)
                after = enhance(harness, inp, size, new, True, out)
                for (label, res) in zip(rows, (bic, before, after)):
                    rows[label].append(score(res, truth, model))
                safe = name.replace('@', '_').replace(',', '_')
                strip = np.concatenate([truth, bic, before, after], axis=1)
                Image.fromarray(strip).save(os.path.join(out, '%s_noise%d.jpg' % (safe, sigma)), quality=92)
        print('== noise sigma %d (%s), %d crops' % (sigma, tier, len(rows['bicubic'])))
        print('%-34s' % '' + ''.join('%8s' % k for k in keys))
        for label, scores in rows.items():
            print('%-34s' % label + ''.join('%8.3f' % np.mean([s[k] for s in scores]) for k in keys))


if __name__ == '__main__':
    main()
