#!/usr/bin/env python3
"""Generates the launcher icons (the "Aperture A" family) as Android vector drawables.

One three-blade aperture whose triangular opening, with a crossbar, reads as the letter A.
Eight color variants; the user picks one in Settings > App icon (AppIcon.kt, LauncherIconSwitcher.kt).

Writes, relative to the repo root:
  app/src/main/res/drawable/ic_launcher_<key>_background.xml / _foreground.xml
  app/src/main/res/drawable/ic_launcher_monochrome.xml   (themed icons + notification icon)
  app/src/main/res/mipmap-anydpi/ic_launcher_<key>.xml   (adaptive icon per variant)
  app/src/main/res/mipmap-anydpi/ic_launcher.xml, ic_launcher_round.xml (the default variant)
With --svg DIR it also writes <key>.svg previews (same geometry) for review and store images.

Python 3 standard library only. Run from anywhere: python3 tools/app-icons/generate.py
"""
import argparse
import math
import os

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
RES = os.path.join(ROOT, "app", "src", "main", "res")
C = 54.0  # center of the 108 x 108 adaptive-icon canvas (visible part: the central 72, safe zone r = 33)
DEFAULT = "coated"  # keep in step with AppIcon.DEFAULT and the enabled alias in AndroidManifest.xml


def f(v):
    return f"{v:.2f}".rstrip("0").rstrip(".")


def poly(pts):
    return "M" + " L".join(f"{f(x)},{f(y)}" for x, y in pts) + " Z"


def circle(r, cx=C, cy=C):
    return (f"M{f(cx - r)},{f(cy)} A{f(r)},{f(r)} 0 1,0 {f(cx + r)},{f(cy)} "
            f"A{f(r)},{f(r)} 0 1,0 {f(cx - r)},{f(cy)} Z")


SQUARE = "M0,0 H108 V108 H0 Z"


def aperture(r_open, r_out, n=3, rot=-90.0):
    """Opening vertices and blade outlines of an n-blade aperture (straight blade edges)."""
    V = [(C + r_open * math.cos(math.radians(rot + 360 * k / n)),
          C + r_open * math.sin(math.radians(rot + 360 * k / n))) for k in range(n)]
    E = []  # each opening edge, extended past its end vertex to the outer circle
    for k in range(n):
        a, b = V[k], V[(k + 1) % n]
        dx, dy = b[0] - a[0], b[1] - a[1]
        length = math.hypot(dx, dy)
        dx, dy = dx / length, dy / length
        ox, oy = b[0] - C, b[1] - C
        bb = ox * dx + oy * dy
        t = -bb + math.sqrt(bb * bb - (ox * ox + oy * oy - r_out * r_out))
        E.append((b[0] + t * dx, b[1] + t * dy))
    span = 2 * math.pi / n
    blades = []
    for k in range(n):
        e1, e0 = E[k], E[k - 1]
        a1 = math.atan2(e1[1] - C, e1[0] - C)
        a0 = math.atan2(e0[1] - C, e0[0] - C)
        d = (a0 - a1) % (2 * math.pi)
        step = d if abs(d - span) < abs((2 * math.pi - d) - span) else -(2 * math.pi - d)
        pts = [V[k], e1] + [(C + r_out * math.cos(a1 + step * i / 24), C + r_out * math.sin(a1 + step * i / 24))
                            for i in range(1, 24)] + [e0]
        blades.append(pts)
    return V, blades


def crossbar(V, y0, h):
    """The A's crossbar: the band y0..y0+h cut to the triangle (apex V[0], base V[1]-V[2])."""
    top, right, left = V[0], V[1], V[2]

    def x_at(edge_end, y):
        t = (y - top[1]) / (edge_end[1] - top[1])
        return top[0] + t * (edge_end[0] - top[0])

    y1 = y0 + h
    return [(x_at(left, y0), y0), (x_at(right, y0), y0), (x_at(right, y1), y1), (x_at(left, y1), y1)]


def linear(x1, y1, x2, y2, *stops):
    return {"type": "linear", "x1": x1, "y1": y1, "x2": x2, "y2": y2, "stops": stops}


def radial(cx, cy, r, *stops):
    return {"type": "radial", "cx": cx, "cy": cy, "r": r, "stops": stops}


def variant(bg, disc, shades, opening, bar=None, seam=None, seam_w=1.3, r_open=17.5, r_out=29.0,
            bar_y=52.5, bar_h=3.4, barrel=None, round_open=False):
    """Returns (background shapes, foreground shapes) for one color variant."""
    V, blades = aperture(r_open, r_out)
    seam = seam or disc
    fg = []
    if barrel:  # lens barrel around the aperture: (color, accent ring color)
        fg.append({"d": circle(33), "fill": barrel[0]})
        fg.append({"d": circle(31.6), "stroke": barrel[1], "sw": 1.2})
    fg.append({"d": circle(r_out + 1.5), "fill": disc})
    for pts, color in zip(blades, shades):
        fg.append({"d": poly(pts), "fill": color, "stroke": seam, "sw": seam_w})
    if callable(opening):  # gradients sized to the opening
        xs = [p[0] for p in V]
        ys = [p[1] for p in V]
        opening = opening(min(xs), min(ys), max(xs), max(ys))
    fg.append({"d": poly(V), "fill": opening, "stroke": seam, "sw": 2.4 if round_open else seam_w})
    fg.append({"d": poly(crossbar(V, bar_y, bar_h)), "fill": bar or disc})
    return [{"d": SQUARE, "fill": bg}], fg


def glow(x0, y0, x1, y1):
    w, h = x1 - x0, y1 - y0
    return radial(x0 + 0.45 * w, y0 + 0.4 * h, 0.7 * max(w, h),
                  (0, "#FFE0A3"), (0.5, "#FFB547"), (1, "#E06A12"))


def coating(x0, y0, x1, y1):
    return linear(x0, y0, x1, y1, (0, "#5EE0B5"), (0.5, "#3B6FD8"), (1, "#8E44C9"))


# key -> geometry. Keys are resource-name parts; AppIcon.kt maps them to aliases and labels.
VARIANTS = {
    "original": variant("#0B57D0", "#062E6F", ["#F2F4F7", "#C9D2DE", "#DDE3EB"], "#FFB547"),
    "night": variant("#14171C", "#05080D", ["#1462E0", "#0842A0", "#0B57D0"], "#FFB547"),
    "amber": variant("#FFB547", "#062E6F", ["#0B57D0", "#0842A0", "#1462E0"], "#FFFFFF"),
    "paper": variant("#F4F1EA", "#F4F1EA", ["#1B1F27", "#2B2D31", "#3A3D44"], "#0B57D0",
                     bar="#1B1F27", seam_w=2.2),
    "lens_barrel": variant("#0B57D0", "#05080D", ["#2B2D31", "#1F2226", "#34373D"], glow,
                           barrel=("#14171C", "#FFB547"), r_out=26, r_open=15.5, bar_y=51.5),
    "glass_glow": variant(linear(0, 0, 108, 108, (0, "#1A6BEB"), (1, "#0842A0")), "#062E6F",
                          ["#F2F4F7", "#C9D2DE", "#DDE3EB"], glow),
    "coated": variant("#111418", "#05080D", ["#2B2D31", "#1F2226", "#34373D"], coating),
    "soft": variant("#D3E3FD", "#0842A0", ["#FFFFFF", "#E8EEF8", "#F3F6FB"], "#FF8A3D", round_open=True),
}


def monochrome():
    """Themed-icon silhouette: the disc with the A cut out (evenOdd); only alpha matters."""
    V, _ = aperture(17.5, 29.0)
    return [{"d": circle(30.5) + " " + poly(V), "fill": "#FFFFFFFF", "evenodd": True},
            {"d": poly(crossbar(V, 52.5, 3.4)), "fill": "#FFFFFFFF"}]


# ---- Android vector drawable output ----

def vd_gradient(g, attr):
    head = (f'            <aapt:attr name="android:{attr}">\n'
            f'                <gradient')
    if g["type"] == "linear":
        head += (f' android:type="linear" android:startX="{f(g["x1"])}" android:startY="{f(g["y1"])}"'
                 f' android:endX="{f(g["x2"])}" android:endY="{f(g["y2"])}">\n')
    else:
        head += (f' android:type="radial" android:centerX="{f(g["cx"])}" android:centerY="{f(g["cy"])}"'
                 f' android:gradientRadius="{f(g["r"])}">\n')
    items = "".join(f'                    <item android:offset="{o}" android:color="{c}" />\n' for o, c in g["stops"])
    return head + items + "                </gradient>\n            </aapt:attr>\n"


def vd(shapes, comment):
    uses_aapt = any(isinstance(s.get("fill"), dict) for s in shapes)
    ns = ' xmlns:aapt="http://schemas.android.com/aapt"' if uses_aapt else ""
    out = ['<?xml version="1.0" encoding="utf-8"?>',
           f"<!-- {comment} Generated by tools/app-icons/generate.py: edit that, not this file. -->",
           f'<vector xmlns:android="http://schemas.android.com/apk/res/android"{ns}',
           '    android:width="108dp"', '    android:height="108dp"',
           '    android:viewportWidth="108"', '    android:viewportHeight="108">']
    for s in shapes:
        attrs = [f'android:pathData="{s["d"]}"']
        fill = s.get("fill")
        if isinstance(fill, str):
            attrs.append(f'android:fillColor="{fill}"')
        if s.get("evenodd"):
            attrs.append('android:fillType="evenOdd"')
        if s.get("stroke"):
            attrs += [f'android:strokeColor="{s["stroke"]}"', f'android:strokeWidth="{f(s["sw"])}"',
                      'android:strokeLineJoin="round"']
        body = "    <path\n" + "".join(f"        {a}\n" for a in attrs)
        if isinstance(fill, dict):
            out.append(body.rstrip("\n") + ">\n" + vd_gradient(fill, "fillColor") + "    </path>")
        else:
            out.append(body.rstrip("\n") + " />")
    out.append("</vector>\n")
    return "\n".join(out)


def adaptive(key):
    return ('<?xml version="1.0" encoding="utf-8"?>\n'
            "<!-- Generated by tools/app-icons/generate.py. -->\n"
            '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
            f'    <background android:drawable="@drawable/ic_launcher_{key}_background" />\n'
            f'    <foreground android:drawable="@drawable/ic_launcher_{key}_foreground" />\n'
            '    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />\n'
            "</adaptive-icon>\n")


# ---- SVG preview output ----

def svg(shapes, size=512):
    defs, body = [], []
    for i, s in enumerate(shapes):
        fill = s.get("fill")
        if isinstance(fill, dict):
            gid = f"g{i}"
            stops = "".join(f'<stop offset="{o}" stop-color="{c}"/>' for o, c in fill["stops"])
            if fill["type"] == "linear":
                defs.append(f'<linearGradient id="{gid}" gradientUnits="userSpaceOnUse" x1="{f(fill["x1"])}" '
                            f'y1="{f(fill["y1"])}" x2="{f(fill["x2"])}" y2="{f(fill["y2"])}">{stops}</linearGradient>')
            else:
                defs.append(f'<radialGradient id="{gid}" gradientUnits="userSpaceOnUse" cx="{f(fill["cx"])}" '
                            f'cy="{f(fill["cy"])}" r="{f(fill["r"])}">{stops}</radialGradient>')
            fill = f"url(#{gid})"
        a = f'd="{s["d"]}" fill="{fill or "none"}"'
        if s.get("evenodd"):
            a += ' fill-rule="evenodd"'
        if s.get("stroke"):
            a += f' stroke="{s["stroke"]}" stroke-width="{f(s["sw"])}" stroke-linejoin="round"'
        body.append(f"<path {a}/>")
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" width="{size}" height="{size}">'
            f'<defs>{"".join(defs)}</defs>{"".join(body)}</svg>')


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--svg", metavar="DIR", help="also write SVG previews here")
    args = ap.parse_args()
    for key, (bg, fg) in VARIANTS.items():
        write(os.path.join(RES, "drawable", f"ic_launcher_{key}_background.xml"),
              vd(bg, f"App icon '{key}': background layer."))
        write(os.path.join(RES, "drawable", f"ic_launcher_{key}_foreground.xml"),
              vd(fg, f"App icon '{key}': foreground layer (aperture A)."))
        write(os.path.join(RES, "mipmap-anydpi", f"ic_launcher_{key}.xml"), adaptive(key))
        if args.svg:
            write(os.path.join(args.svg, f"{key}.svg"), svg(bg + fg))
            write(os.path.join(args.svg, f"{key}_foreground.svg"), svg(fg))
    write(os.path.join(RES, "drawable", "ic_launcher_monochrome.xml"),
          vd(monochrome(), "Themed-icon silhouette (Android 13+) and notification icon: the system tints it, so only alpha matters; the A is cut out (evenOdd)."))
    for name in ("ic_launcher", "ic_launcher_round"):
        write(os.path.join(RES, "mipmap-anydpi", f"{name}.xml"), adaptive(DEFAULT))
    if args.svg:
        write(os.path.join(args.svg, "monochrome.svg"), svg(monochrome()))
    print(f"wrote {len(VARIANTS)} variants (default: {DEFAULT})")


if __name__ == "__main__":
    main()
