#!/usr/bin/env python3
"""
make_icons.py - regenerate every Fastmoor icon asset from hand-built geometry.

No image generator, no tracing. The glyph (a ship's anchor whose ring is the
"dot" of a Wi-Fi symbol, with two signal arcs radiating from it) is defined
below from plain primitives - annular sectors, a ring, a round-capped bar, a
shank split by two rope-wrap notches, two arrow-head flukes - in the 108-unit
adaptive-icon frame. The same path data feeds the PNG rasteriser and the
VectorDrawable writer, so bitmaps and vectors cannot drift apart. The preview
sheet renders the two VectorDrawables by parsing the XML files that were just
written, so it also checks the XML path data.

Deterministic: a pure numpy scanline rasteriser (no anti-aliasing of its own),
4x supersampling, LANCZOS downscale, PNGs saved without timestamps or text
chunks. Running it twice produces byte-identical files.

Usage:
    python3 tools/make_icons.py              # write res/ assets + docs/icon-preview.png
    python3 tools/make_icons.py --hashes     # same, then print sha256 of every output
    python3 tools/make_icons.py --root DIR   # project root (default: parent of tools/)
"""
import argparse
import hashlib
import math
import os
import re
import sys

import numpy as np
from PIL import Image, ImageDraw, ImageFont

# --------------------------------------------------------------------------- palette
TEAL = (0x0B, 0x4F, 0x55)    # background
CREAM = (0xF3, 0xEB, 0xDD)   # anchor body
AMBER = (0xF2, 0xB5, 0x44)   # Wi-Fi arcs
WHITE = (0xFF, 0xFF, 0xFF)

SS = 4  # supersampling factor
DENSITIES = [("mdpi", 1.0), ("hdpi", 1.5), ("xhdpi", 2.0), ("xxhdpi", 3.0), ("xxxhdpi", 4.0)]
FRAME = 108.0          # adaptive icon frame (dp)
FG_RADIUS = 29.5       # glyph must fit a circle of this radius around (54,54): 59/108
LEGACY_INSET = 2.0 / 48.0  # legacy icon: 44/48 shape inside the 48 canvas
VISIBLE = 72.0         # launcher shows the central 72/108 of an adaptive icon

ADAPTIVE_XML = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@mipmap/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
    <monochrome android:drawable="@mipmap/ic_launcher_monochrome" />
</adaptive-icon>
"""


# =========================================================================== path model
# A path is a list of absolute commands:
#   ("M", x, y)  ("L", x, y)  ("A", rx, ry, rot, large, sweep, x, y)
#   ("C", x1, y1, x2, y2, x, y)  ("Q", x1, y1, x, y)  ("Z",)
# Coordinates are y-down. Angles below are degrees, measured y-down, so a
# growing angle runs clockwise on screen (= SVG/Android arc sweep flag 1).

def pol(cx, cy, r, deg):
    a = math.radians(deg)
    return (cx + r * math.cos(a), cy + r * math.sin(a))


def sector(cx, cy, ri, ro, a0, a1):
    """Annular sector from angle a0 to a1 (a1 > a0), flat radial ends."""
    large = 1 if (a1 - a0) > 180 else 0
    p0o, p1o = pol(cx, cy, ro, a0), pol(cx, cy, ro, a1)
    p1i, p0i = pol(cx, cy, ri, a1), pol(cx, cy, ri, a0)
    return [("M",) + p0o, ("A", ro, ro, 0, large, 1) + p1o, ("L",) + p1i,
            ("A", ri, ri, 0, large, 0) + p0i, ("Z",)]


def ring(cx, cy, ri, ro):
    """Ring = outer circle (clockwise) + inner circle (counter-clockwise)."""
    return [("M", cx - ro, cy), ("A", ro, ro, 0, 0, 1, cx + ro, cy),
            ("A", ro, ro, 0, 0, 1, cx - ro, cy), ("Z",),
            ("M", cx - ri, cy), ("A", ri, ri, 0, 0, 0, cx + ri, cy),
            ("A", ri, ri, 0, 0, 0, cx - ri, cy), ("Z",)]


def disc(cx, cy, r):
    return [("M", cx - r, cy), ("A", r, r, 0, 0, 1, cx + r, cy),
            ("A", r, r, 0, 0, 1, cx - r, cy), ("Z",)]


def capsule(x0, x1, y0, y1):
    """Horizontal bar with semicircular ends."""
    r = (y1 - y0) / 2.0
    return [("M", x0 + r, y0), ("L", x1 - r, y0), ("A", r, r, 0, 0, 1, x1 - r, y1),
            ("L", x0 + r, y1), ("A", r, r, 0, 0, 1, x0 + r, y0), ("Z",)]


def poly(points):
    cmds = [("M",) + tuple(points[0])]
    cmds += [("L",) + tuple(p) for p in points[1:]]
    cmds.append(("Z",))
    return cmds


def rounded_rect(x0, y0, x1, y1, r):
    return [("M", x0 + r, y0), ("L", x1 - r, y0), ("A", r, r, 0, 0, 1, x1, y0 + r),
            ("L", x1, y1 - r), ("A", r, r, 0, 0, 1, x1 - r, y1), ("L", x0 + r, y1),
            ("A", r, r, 0, 0, 1, x0, y1 - r), ("L", x0, y0 + r),
            ("A", r, r, 0, 0, 1, x0 + r, y0), ("Z",)]


def squircle(cx, cy, half, n=5.0, steps=256):
    """Superellipse |x|^n + |y|^n = half^n as a polygon (launcher 'squircle' mask)."""
    pts = []
    for i in range(steps):
        t = 2.0 * math.pi * i / steps
        c, s = math.cos(t), math.sin(t)
        x = half * math.copysign(abs(c) ** (2.0 / n), c)
        y = half * math.copysign(abs(s) ** (2.0 / n), s)
        pts.append((cx + x, cy + y))
    return poly(pts)


# =========================================================================== the glyph
def glyph(variant="full"):
    """Return [(role, fill_rule, name, cmds)] in raw design units.

    variant "full": launcher / in-app sizes. "small": optical-size cut for the
    24 dp notification icon (heavier arcs, wider gaps, bigger ring hole, no
    rope notches - those would turn to mush at 24 px).
    """
    small = variant == "small"
    cx = 54.0
    out = []

    # ---- Wi-Fi: the anchor ring is the signal dot, two arcs radiate from it.
    ry = 41.0
    ring_ro, ring_ri = (6.0, 2.6) if small else (5.5, 2.55)
    arc_w = 5.0 if small else 4.4
    gap = 3.9 if small else 3.2
    half = 45.0
    r1i = ring_ro + gap
    r1o = r1i + arc_w
    r2i = r1o + gap
    r2o = r2i + arc_w
    out.append(("signal", "nonZero", "wifi arc, outer",
                sector(cx, ry, r2i, r2o, -90 - half, -90 + half)))
    out.append(("signal", "nonZero", "wifi arc, inner",
                sector(cx, ry, r1i, r1o, -90 - half, -90 + half)))
    out.append(("anchor", "evenOdd", "anchor ring (also the wifi dot)",
                ring(cx, ry, ring_ri, ring_ro)))

    # ---- stock (cross bar), round ends
    stock_y0 = ry + ring_ro + (3.4 if small else 3.6)
    stock_h = 5.6 if small else 5.2
    stock_half = 13.2
    out.append(("anchor", "nonZero", "stock",
                capsule(cx - stock_half, cx + stock_half, stock_y0, stock_y0 + stock_h)))

    # ---- arms: one thick arc under the shank, tapered - heaviest at the crown,
    # thinner toward the flukes (outer edge is a circle around the arm centre,
    # inner edge a circle whose centre sits `delta` higher), like a forged anchor.
    acy = stock_y0 + 1.2          # arm circle centre (just under the stock)
    arm_ro = 24.2 if small else 24.0
    arm_ri = arm_ro - (4.6 if small else 4.0)
    delta = 2.4 if small else 2.6
    a_right, a_left = 22.0, 158.0

    def inner_r(a_deg):            # distance from (cx, acy) to the inner edge along angle a
        sa = math.sin(math.radians(a_deg))
        return -delta * sa + math.sqrt(delta * delta * sa * sa - delta * delta + arm_ri * arm_ri)
    po0, po1 = pol(cx, acy, arm_ro, a_right), pol(cx, acy, arm_ro, a_left)
    pi1, pi0 = pol(cx, acy, inner_r(a_left), a_left), pol(cx, acy, inner_r(a_right), a_right)
    out.append(("anchor", "nonZero", "arms (tapered)",
                [("M",) + po0, ("A", arm_ro, arm_ro, 0, 0, 1) + po1, ("L",) + pi1,
                 ("A", arm_ri, arm_ri, 0, 0, 0) + pi0, ("Z",)]))

    # ---- shank, split by two diagonal rope-wrap notches (full variant)
    sw = 3.3 if small else 3.1   # half width
    top = ry + ring_ri + 1.4      # overlaps the ring band, stays out of its hole
    bot = acy - delta + arm_ri + 1.2   # buried in the arms
    xl, xr = cx - sw, cx + sw
    if small:
        out.append(("anchor", "nonZero", "shank", poly([(xl, top), (xr, top), (xr, bot), (xl, bot)])))
    else:
        slope = -0.5              # notches rise to the right
        nw = 1.9                  # notch width (vertical)
        n1, n2 = 63.4, 68.3       # notch centre lines at the shank axis

        def yat(y0, x):
            return y0 + slope * (x - cx)
        segs = [(top, n1 - nw / 2), (n1 + nw / 2, n2 - nw / 2), (n2 + nw / 2, bot)]
        for i, (ya, yb) in enumerate(segs):
            pts = []
            pts += [(xl, ya), (xr, ya)] if i == 0 else [(xl, yat(ya, xl)), (xr, yat(ya, xr))]
            pts += [(xr, yb), (xl, yb)] if i == 2 else [(xr, yat(yb, xr)), (xl, yat(yb, xl))]
            out.append(("anchor", "nonZero", "shank %d/3" % (i + 1), poly(pts)))

    # ---- flukes: arrow heads at the arm tips. Barbs swept back, the outer
    # barb longer than the inner one (like a real palm), and the LEFT fluke a
    # touch heavier than the right - deliberate, so it doesn't read as clip-art.
    def fluke(a_deg, side, k):
        rin = inner_r(a_deg)
        hw = (arm_ro - rin) / 2.0                              # local arm half-thickness
        tx, ty = pol(cx, acy, (arm_ro + rin) / 2.0, a_deg)     # arm centre-line at the tip
        a = math.radians(a_deg)
        nx, ny = math.cos(a), math.sin(a)                      # outward normal
        if side == "left":                                     # tangent, continuing the arm upward
            ux, uy = -math.sin(a), math.cos(a)
        else:
            ux, uy = math.sin(a), -math.cos(a)
        loc = [(-1.4, -(hw - 0.5)),                            # inner join (inside the arm)
               (-3.3 * k, -(hw + 2.3 * k)),                    # inner barb
               (6.6 * k, 0.7),                                 # point
               (-4.3 * k, hw + 3.7 * k),                       # outer barb
               (-1.4, hw - 0.5)]                               # outer join (inside the arm)
        return poly([(tx + t * ux + n * nx, ty + t * uy + n * ny) for t, n in loc])

    kl, kr = (1.10, 1.0)
    if small:
        kl, kr = 1.14, 1.04
    out.append(("anchor", "nonZero", "fluke, left (heavier)", fluke(a_left, "left", kl)))
    out.append(("anchor", "nonZero", "fluke, right", fluke(a_right, "right", kr)))
    return out


# =========================================================================== geometry utils
def xf_apply(xf, x, y):
    s, tx, ty = xf
    return (x * s + tx, y * s + ty)


def transform_cmds(cmds, xf):
    s = xf[0]
    out = []
    for c in cmds:
        k = c[0]
        if k in "ML":
            out.append((k,) + xf_apply(xf, c[1], c[2]))
        elif k == "A":
            rx, ry, rot, la, sw, x, y = c[1:]
            out.append(("A", rx * s, ry * s, rot, la, sw) + xf_apply(xf, x, y))
        elif k == "C":
            out.append(("C",) + xf_apply(xf, c[1], c[2]) + xf_apply(xf, c[3], c[4]) + xf_apply(xf, c[5], c[6]))
        elif k == "Q":
            out.append(("Q",) + xf_apply(xf, c[1], c[2]) + xf_apply(xf, c[3], c[4]))
        else:
            out.append(c)
    return out


def arc_pts(x1, y1, rx, ry, phi, fa, fs, x2, y2, px_scale, tol=0.04):
    """SVG/Android elliptical arc -> points (excluding start), per SVG spec F.6.5."""
    if rx == 0 or ry == 0 or (x1 == x2 and y1 == y2):
        return [(x2, y2)]
    p = math.radians(phi)
    cp, sp = math.cos(p), math.sin(p)
    dx, dy = (x1 - x2) / 2.0, (y1 - y2) / 2.0
    x1p, y1p = cp * dx + sp * dy, -sp * dx + cp * dy
    rx, ry = abs(rx), abs(ry)
    lam = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
    if lam > 1:
        f = math.sqrt(lam)
        rx, ry = rx * f, ry * f
    num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
    den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
    co = math.sqrt(max(0.0, num / den)) if den else 0.0
    if fa == fs:
        co = -co
    cxp, cyp = co * rx * y1p / ry, -co * ry * x1p / rx
    cx = cp * cxp - sp * cyp + (x1 + x2) / 2.0
    cy = sp * cxp + cp * cyp + (y1 + y2) / 2.0

    def ang(ux, uy, vx, vy):
        return math.atan2(ux * vy - uy * vx, ux * vx + uy * vy)
    ux, uy = (x1p - cxp) / rx, (y1p - cyp) / ry
    vx, vy = (-x1p - cxp) / rx, (-y1p - cyp) / ry
    t1 = ang(1, 0, ux, uy)
    dt = ang(ux, uy, vx, vy)
    if not fs and dt > 0:
        dt -= 2 * math.pi
    elif fs and dt < 0:
        dt += 2 * math.pi
    r_px = max(rx, ry) * px_scale
    step = math.sqrt(8.0 * tol / max(r_px, 1e-6))
    n = max(8, int(math.ceil(abs(dt) / step)))
    pts = []
    for i in range(1, n + 1):
        t = t1 + dt * i / n
        ex, ey = rx * math.cos(t), ry * math.sin(t)
        pts.append((cx + cp * ex - sp * ey, cy + sp * ex + cp * ey))
    pts[-1] = (x2, y2)
    return pts


def flatten(cmds, xf=(1.0, 0.0, 0.0)):
    """Commands (any unit) -> list of closed contours in pixels, via transform xf."""
    cmds = transform_cmds(cmds, xf)
    contours, cur = [], []
    start = (0.0, 0.0)
    pos = (0.0, 0.0)
    for c in cmds:
        k = c[0]
        if k == "M":
            if len(cur) > 2:
                contours.append(cur)
            pos = start = (c[1], c[2])
            cur = [pos]
        elif k == "L":
            pos = (c[1], c[2])
            cur.append(pos)
        elif k == "A":
            pts = arc_pts(pos[0], pos[1], c[1], c[2], c[3], c[4], c[5], c[6], c[7], 1.0)
            cur.extend(pts)
            pos = pts[-1]
        elif k in "CQ":
            if k == "Q":
                q1 = (c[1], c[2])
                p1 = (pos[0] + 2.0 / 3 * (q1[0] - pos[0]), pos[1] + 2.0 / 3 * (q1[1] - pos[1]))
                p3 = (c[3], c[4])
                p2 = (p3[0] + 2.0 / 3 * (q1[0] - p3[0]), p3[1] + 2.0 / 3 * (q1[1] - p3[1]))
            else:
                p1, p2, p3 = (c[1], c[2]), (c[3], c[4]), (c[5], c[6])
            p0 = pos
            ln = (math.dist(p0, p1) + math.dist(p1, p2) + math.dist(p2, p3))
            n = max(8, int(math.ceil(ln / 1.5)))
            for i in range(1, n + 1):
                t = i / n
                mt = 1 - t
                cur.append((mt ** 3 * p0[0] + 3 * mt * mt * t * p1[0] + 3 * mt * t * t * p2[0] + t ** 3 * p3[0],
                            mt ** 3 * p0[1] + 3 * mt * mt * t * p1[1] + 3 * mt * t * t * p2[1] + t ** 3 * p3[1]))
            pos = p3
        elif k == "Z":
            if len(cur) > 2:
                contours.append(cur)
            cur = []
            pos = start
    if len(cur) > 2:
        contours.append(cur)
    return contours


def raster(contours, w, h, rule="nonZero"):
    """Scanline fill sampled at pixel centres. Returns bool array (h, w)."""
    xs0, ys0, xs1, ys1 = [], [], [], []
    for c in contours:
        n = len(c)
        for i in range(n):
            (x0, y0), (x1, y1) = c[i], c[(i + 1) % n]
            if y0 != y1:
                xs0.append(x0); ys0.append(y0); xs1.append(x1); ys1.append(y1)
    if not xs0:
        return np.zeros((h, w), bool)
    x0 = np.array(xs0); y0 = np.array(ys0); x1 = np.array(xs1); y1 = np.array(ys1)
    wdir = np.where(y1 > y0, 1, -1)
    ymin, ymax = np.minimum(y0, y1), np.maximum(y0, y1)
    r0 = np.clip(np.ceil(ymin - 0.5).astype(np.int64), 0, h)
    r1 = np.clip(np.ceil(ymax - 0.5).astype(np.int64), 0, h)   # exclusive
    cnt = np.maximum(r1 - r0, 0)
    tot = int(cnt.sum())
    if tot == 0:
        return np.zeros((h, w), bool)
    eidx = np.repeat(np.arange(len(x0)), cnt)
    offs = np.arange(tot) - np.repeat(np.cumsum(cnt) - cnt, cnt)
    rows = r0[eidx] + offs
    yc = rows + 0.5
    xc = x0[eidx] + (yc - y0[eidx]) * (x1[eidx] - x0[eidx]) / (y1[eidx] - y0[eidx])
    wd = wdir[eidx]
    order = np.lexsort((xc, rows))
    rows, xc, wd = rows[order], xc[order], wd[order]
    wind = np.cumsum(wd)          # closed contours: winding returns to 0 at each row end
    inside = (wind % 2 == 1) if rule == "evenOdd" else (wind != 0)
    same = np.zeros(len(rows), bool)
    same[:-1] = rows[:-1] == rows[1:]
    sel = inside & same
    sel_idx = np.nonzero(sel)[0]
    ra = rows[sel_idx]
    ca = np.clip(np.ceil(xc[sel_idx] - 0.5).astype(np.int64), 0, w)
    cb = np.clip(np.ceil(xc[sel_idx + 1] - 0.5).astype(np.int64), 0, w)
    acc = np.zeros((h, w + 1), np.int32)
    np.add.at(acc, (ra, ca), 1)
    np.add.at(acc, (ra, cb), -1)
    return np.cumsum(acc, axis=1)[:, :w] > 0


def coverage(paths, xf, w, h):
    """paths: [(rule, cmds)] in source units; xf maps source -> FINAL pixels.
    Rasterise at SS x and LANCZOS-downscale -> float coverage array (h, w)."""
    big = np.zeros((h * SS, w * SS), bool)
    xs = (xf[0] * SS, xf[1] * SS, xf[2] * SS)
    for rule, cmds in paths:
        big |= raster(flatten(cmds, xs), w * SS, h * SS, rule)
    im = Image.fromarray((big * 255).astype(np.uint8), "L")
    im = im.resize((w, h), Image.LANCZOS)
    return np.asarray(im, dtype=np.float64) / 255.0


def compose(layers, w, h, base=None, base_alpha=None):
    """Flat 'over' compositing of solid colours by coverage.
    layers: [(rgb, cov)]. base: rgb or None (transparent). Returns RGBA Image."""
    rgb = np.zeros((h, w, 3))
    a = np.zeros((h, w))
    if base is not None:
        rgb[:] = np.array(base, float)
        a[:] = 1.0 if base_alpha is None else base_alpha
    for col, cov in layers:
        col = np.array(col, float)
        na = cov + a * (1 - cov)
        safe = np.where(na > 0, na, 1.0)
        rgb = (col * cov[..., None] + rgb * (a * (1 - cov))[..., None]) / safe[..., None]
        a = na
    if base is not None and base_alpha is not None:
        a = np.minimum(a, base_alpha)   # glyph never extends past the base shape
    out = np.dstack([np.clip(np.rint(rgb), 0, 255), np.clip(np.rint(a * 255), 0, 255)]).astype(np.uint8)
    return Image.fromarray(out, "RGBA")


# =========================================================================== fitting
def all_points(gl, xf=(1.0, 0.0, 0.0)):
    pts = []
    for _, _, _, cmds in gl:
        for c in flatten(cmds, (xf[0] * 20, xf[1] * 20, xf[2] * 20)):
            pts.extend((x / 20.0, y / 20.0) for x, y in c)
    return np.array(pts)


def fit_circle_xf(gl, cx_axis=54.0, target_r=FG_RADIUS, centre=(54.0, 54.0), lift=0.6):
    """Uniform scale + translate so the glyph fits a circle of target_r around
    `centre`. Horizontal anchor = the shank axis (kept on the centre line);
    vertically the bbox is centred, then lifted by `lift` frame units because
    the heavy arms sit low and the thin arcs read lighter."""
    pts = all_points(gl)
    lo, hi = pts[:, 1].min(), pts[:, 1].max()
    cy = (lo + hi) / 2.0
    # scale so the farthest point lands on target_r once the bbox centre (lifted) is at `centre`
    s = 1.0
    for _ in range(50):           # fixed-point: lift is in frame units, so iterate on s
        oy = cy + lift / s
        r = np.sqrt((pts[:, 0] - cx_axis) ** 2 + (pts[:, 1] - oy) ** 2).max()
        s = target_r / r
    oy = cy + lift / s
    return (s, centre[0] - cx_axis * s, centre[1] - oy * s)


def fit_box_xf(gl, viewport, pad):
    """Uniform scale + translate so the glyph's bbox fits viewport-2*pad, centred."""
    pts = all_points(gl)
    x0, y0 = pts.min(axis=0)
    x1, y1 = pts.max(axis=0)
    s = (viewport - 2 * pad) / max(x1 - x0, y1 - y0)
    tx = viewport / 2.0 - (x0 + x1) / 2.0 * s
    ty = viewport / 2.0 - (y0 + y1) / 2.0 * s
    return (s, tx, ty)


def compose_xf(a, b):
    """apply a, then b"""
    return (a[0] * b[0], a[1] * b[0] + b[1], a[2] * b[0] + b[2])


# =========================================================================== vector drawable I/O
def fmt(v):
    s = "%.3f" % v
    s = s.rstrip("0").rstrip(".")
    return "0" if s in ("-0", "", "-") else s


def to_path_data(cmds):
    parts = []
    for c in cmds:
        k = c[0]
        if k in "ML":
            parts.append("%s%s,%s" % (k, fmt(c[1]), fmt(c[2])))
        elif k == "A":
            rx, ry, rot, la, sw, x, y = c[1:]
            parts.append("A%s,%s %s %d,%d %s,%s" % (fmt(rx), fmt(ry), fmt(rot), la, sw, fmt(x), fmt(y)))
        elif k == "C":
            parts.append("C" + " ".join("%s,%s" % (fmt(c[i]), fmt(c[i + 1])) for i in (1, 3, 5)))
        elif k == "Q":
            parts.append("Q" + " ".join("%s,%s" % (fmt(c[i]), fmt(c[i + 1])) for i in (1, 3)))
        elif k == "Z":
            parts.append("Z")
    return " ".join(parts)


def vector_xml(comment, size_dp, viewport, paths):
    """paths: [(argb_hex, rule, name, cmds_in_viewport_units)]"""
    lines = ['<?xml version="1.0" encoding="utf-8"?>',
             "<!-- %s -->" % comment,
             '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
             '    android:width="%ddp"' % size_dp,
             '    android:height="%ddp"' % size_dp,
             '    android:viewportWidth="%s"' % fmt(viewport),
             '    android:viewportHeight="%s">' % fmt(viewport)]
    for col, rule, name, cmds in paths:
        lines.append("    <!-- %s -->" % name)
        lines.append("    <path")
        lines.append('        android:fillColor="%s"' % col)
        if rule == "evenOdd":
            lines.append('        android:fillType="evenOdd"')
        lines.append('        android:pathData="%s" />' % to_path_data(cmds))
    lines.append("</vector>")
    return "\n".join(lines) + "\n"


_TOK = re.compile(r"[MmLlHhVvCcQqAaZz]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")


def parse_path_data(d):
    """Android/SVG path data (M L H V C Q A Z, abs+rel) -> absolute command list."""
    toks = _TOK.findall(d)
    i, out = 0, []
    cmd = None
    pos = (0.0, 0.0)
    start = (0.0, 0.0)
    nargs = {"M": 2, "L": 2, "H": 1, "V": 1, "C": 6, "Q": 4, "A": 7, "Z": 0}
    while i < len(toks):
        t = toks[i]
        if t.isalpha():
            cmd = t
            i += 1
            if cmd in "Zz":
                out.append(("Z",))
                pos = start
                continue
        elif cmd is None:
            raise ValueError("path data must start with a command")
        up = cmd.upper()
        rel = cmd.islower()
        n = nargs[up]
        a = [float(x) for x in toks[i:i + n]]
        if len(a) < n:
            raise ValueError("truncated path data")
        i += n
        ox, oy = pos if rel else (0.0, 0.0)
        if up == "M":
            pos = start = (a[0] + ox, a[1] + oy)
            out.append(("M",) + pos)
            cmd = "l" if rel else "L"
        elif up == "L":
            pos = (a[0] + ox, a[1] + oy)
            out.append(("L",) + pos)
        elif up == "H":
            pos = (a[0] + ox, pos[1])
            out.append(("L",) + pos)
        elif up == "V":
            pos = (pos[0], a[0] + oy)
            out.append(("L",) + pos)
        elif up == "C":
            out.append(("C", a[0] + ox, a[1] + oy, a[2] + ox, a[3] + oy, a[4] + ox, a[5] + oy))
            pos = (a[4] + ox, a[5] + oy)
        elif up == "Q":
            out.append(("Q", a[0] + ox, a[1] + oy, a[2] + ox, a[3] + oy))
            pos = (a[2] + ox, a[3] + oy)
        elif up == "A":
            out.append(("A", a[0], a[1], a[2], int(a[3]), int(a[4]), a[5] + ox, a[6] + oy))
            pos = (a[5] + ox, a[6] + oy)
    return out


def read_vector(path):
    """Minimal VectorDrawable reader for the preview: [(argb, rule, cmds)], viewport."""
    import xml.dom.minidom
    doc = xml.dom.minidom.parse(path)
    v = doc.documentElement
    vp = float(v.getAttribute("android:viewportWidth"))
    out = []
    for p in v.getElementsByTagName("path"):
        col = p.getAttribute("android:fillColor")
        rule = p.getAttribute("android:fillType") or "nonZero"
        out.append((col, rule, parse_path_data(p.getAttribute("android:pathData"))))
    return out, vp


def argb(hexstr):
    h = hexstr.lstrip("#")
    if len(h) == 8:
        h = h[2:]
    return tuple(int(h[i:i + 2], 16) for i in (0, 2, 4))


# =========================================================================== layer renderers
def role_paths(gl, xf, roles):
    return [(rule, transform_cmds(cmds, xf)) for role, rule, _, cmds in gl if role in roles]


def render_glyph_layers(gl, xf_px, w, h):
    """xf_px: design units -> final pixels. Returns (cream_cov, amber_cov)."""
    cream = coverage(role_paths(gl, xf_px, ("anchor",)), (1.0, 0.0, 0.0), w, h)
    amber = coverage(role_paths(gl, xf_px, ("signal",)), (1.0, 0.0, 0.0), w, h)
    return cream, amber


def adaptive_px_xf(fit, n):
    """design -> 108 frame (fit) -> n px."""
    return compose_xf(fit, (n / FRAME, 0.0, 0.0))


def legacy_px_xf(fit, n):
    """design -> 108 frame -> legacy canvas: the central 72/108 maps onto the
    44/48 shape, so a legacy icon looks exactly like the adaptive one."""
    shape = n * (1 - 2 * LEGACY_INSET)
    s = shape / VISIBLE
    return compose_xf(fit, (s, n / 2.0 - 54.0 * s, n / 2.0 - 54.0 * s))


def legacy_shape(n, kind):
    m = n * LEGACY_INSET
    if kind == "round":
        return disc(n / 2.0, n / 2.0, n / 2.0 - m)
    side = n - 2 * m
    return rounded_rect(m, m, n - m, n - m, side * 0.2)


def make_background(n):
    return Image.new("RGB", (n, n), TEAL)


def make_foreground(gl, fit, n):
    cream, amber = render_glyph_layers(gl, adaptive_px_xf(fit, n), n, n)
    return compose([(CREAM, cream), (AMBER, amber)], n, n)


def make_monochrome(gl, fit, n):
    cov = coverage(role_paths(gl, adaptive_px_xf(fit, n), ("anchor", "signal")), (1.0, 0.0, 0.0), n, n)
    return compose([(WHITE, cov)], n, n)


def make_legacy(gl, fit, n, kind):
    shape = coverage([("nonZero", legacy_shape(n, kind))], (1.0, 0.0, 0.0), n, n)
    cream, amber = render_glyph_layers(gl, legacy_px_xf(fit, n), n, n)
    return compose([(CREAM, cream), (AMBER, amber)], n, n, base=TEAL, base_alpha=shape)


def save_png(im, path):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    im.save(path, format="PNG", optimize=False, compress_level=9)


def write_text(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)


# =========================================================================== preview sheet
def font(sz, bold=False):
    p = "/usr/share/fonts/truetype/dejavu/DejaVuSans%s.ttf" % ("-Bold" if bold else "")
    try:
        return ImageFont.truetype(p, sz)
    except OSError:
        return ImageFont.load_default()


def mask_shape(kind, n):
    """Launcher masks over the visible 72/108 crop, scaled to n px."""
    if kind == "circle":
        return disc(n / 2.0, n / 2.0, n / 2.0)
    if kind == "squircle":
        return squircle(n / 2.0, n / 2.0, n / 2.0, 5.0)
    if kind == "teardrop":
        r = n / 2.0
        return [("M", 0, r), ("A", r, r, 0, 0, 1, r, 0), ("L", n, 0), ("L", n, r),
                ("A", r, r, 0, 0, 1, r, n), ("A", r, r, 0, 0, 1, 0, r), ("Z",)]
    return rounded_rect(0, 0, n, n, n * 0.2)


def adaptive_masked(gl, fit, n, kind, mono=None):
    """Launcher-style render: layers cropped to the central 72/108, masked."""
    s = n / VISIBLE
    xf = compose_xf(fit, (s, -18.0 * s, -18.0 * s))
    shape = coverage([("nonZero", mask_shape(kind, n))], (1.0, 0.0, 0.0), n, n)
    if mono:
        bg, fg = mono
        cov = coverage(role_paths(gl, xf, ("anchor", "signal")), (1.0, 0.0, 0.0), n, n)
        return compose([(fg, cov)], n, n, base=bg, base_alpha=shape)
    cream, amber = render_glyph_layers(gl, xf, n, n)
    return compose([(CREAM, cream), (AMBER, amber)], n, n, base=TEAL, base_alpha=shape)


def render_vector(path, px, colour_override=None):
    paths, vp = read_vector(path)
    s = px / vp
    layers = []
    for col, rule, cmds in paths:
        rgb = colour_override or argb(col)
        layers.append((rgb, coverage([(rule, cmds)], (s, 0.0, 0.0), px, px)))
    # merge same colours to avoid double-blending seams
    merged = {}
    for rgb, cov in layers:
        merged[rgb] = np.maximum(merged.get(rgb, 0), cov)
    return compose([(k, merged[k]) for k in sorted(merged)], px, px)


def nearest(im, k):
    return im.resize((im.width * k, im.height * k), Image.NEAREST)


def checker(w, h, c1=(200, 200, 200), c2=(235, 235, 235), sq=8):
    yy, xx = np.mgrid[0:h, 0:w]
    m = ((yy // sq + xx // sq) % 2).astype(bool)
    arr = np.where(m[..., None], np.array(c1, np.uint8), np.array(c2, np.uint8)).astype(np.uint8)
    return Image.fromarray(arr, "RGB")


def build_preview(root, res, gl_full, fit, stat_xml, mark_xml):
    W, H = 1500, 1650
    sheet = Image.new("RGB", (W, H), (246, 244, 240))
    d = ImageDraw.Draw(sheet)
    f_h = font(26, True)
    f_s = font(16, True)
    f_t = font(14)
    ink = (34, 38, 40)
    mute = (96, 102, 106)

    def paste(im, x, y):
        if im.mode == "RGBA":
            sheet.paste(im, (x, y), im)
        else:
            sheet.paste(im, (x, y))

    d.text((40, 26), "Fastmoor - icon preview", fill=ink, font=f_h)
    d.text((40, 62), "Generated by tools/make_icons.py from hand-built geometry. "
           "Palette #0B4F55 / #F3EBDD / #F2B544.", fill=mute, font=f_t)

    # ---- 1. adaptive icon, masks, on light + dark wallpapers
    y = 100
    kinds = [("circle", "circle"), ("squircle", "squircle"), ("rounded", "rounded square"), ("teardrop", "teardrop")]
    for wi, (wall, label_col, title) in enumerate([((226, 221, 210), ink, "Light wallpaper"),
                                                    ((24, 28, 31), (230, 230, 230), "Dark wallpaper")]):
        x0 = 40 + wi * 720
        d.rectangle([x0, y, x0 + 700, y + 300], fill=wall)
        d.text((x0 + 16, y + 12), title + "  (adaptive layers, launcher masks)", fill=label_col, font=f_s)
        for i, (k, name) in enumerate(kinds):
            ix = x0 + 22 + i * 170
            paste(adaptive_masked(gl_full, fit, 144, k), ix, y + 48)
            d.text((ix, y + 200), name, fill=label_col, font=f_t)
            paste(adaptive_masked(gl_full, fit, 48, k), ix + 48, y + 228)
        d.text((x0 + 16, y + 280), "144 px and 48 px", fill=label_col, font=f_t)

    # ---- 2. legacy icons 48 px 1:1 and 4x nearest
    y = 430
    d.text((40, y), "Legacy mipmap-mdpi 48 px: 1:1 and 4x nearest-neighbour", fill=ink, font=f_s)
    leg = Image.open(os.path.join(res, "mipmap-mdpi", "ic_launcher.png")).convert("RGBA")
    legr = Image.open(os.path.join(res, "mipmap-mdpi", "ic_launcher_round.png")).convert("RGBA")
    for wi, wall in enumerate([(226, 221, 210), (24, 28, 31)]):
        x0 = 40 + wi * 720
        d.rectangle([x0, y + 30, x0 + 700, y + 270], fill=wall)
        paste(leg, x0 + 20, y + 50)
        paste(legr, x0 + 20, y + 120)
        paste(nearest(leg, 4), x0 + 100, y + 50)
        paste(nearest(legr, 4), x0 + 320, y + 50)
        x192 = Image.open(os.path.join(res, "mipmap-xxxhdpi", "ic_launcher_round.png")).convert("RGBA")
        paste(x192.resize((144, 144), Image.LANCZOS), x0 + 540, y + 60)
        col = ink if wi == 0 else (230, 230, 230)
        d.text((x0 + 20, y + 245), "1:1", fill=col, font=f_t)
        d.text((x0 + 100, y + 245), "ic_launcher x4", fill=col, font=f_t)
        d.text((x0 + 320, y + 245), "ic_launcher_round x4", fill=col, font=f_t)
        d.text((x0 + 540, y + 245), "xxxhdpi round", fill=col, font=f_t)

    # ---- 3. themed (monochrome) icons
    y = 730
    d.text((40, y), "Themed icon (monochrome layer, Android 13+), light and dark system themes", fill=ink, font=f_s)
    themes = [((226, 221, 210), (214, 232, 229), (24, 72, 76), "light"),
              ((24, 28, 31), (35, 50, 52), (178, 220, 214), "dark")]
    mono = Image.open(os.path.join(res, "mipmap-xxhdpi", "ic_launcher_monochrome.png")).convert("RGBA")
    mono162 = mono.resize((162, 162), Image.LANCZOS)
    for wi, (wall, tbg, tfg, name) in enumerate(themes):
        x0 = 40 + wi * 720
        col = ink if wi == 0 else (230, 230, 230)
        d.rectangle([x0, y + 30, x0 + 700, y + 300], fill=wall)
        for i, k in enumerate(["circle", "squircle", "rounded"]):
            ix = x0 + 20 + i * 160
            paste(adaptive_masked(gl_full, fit, 144, k, mono=(tbg, tfg)), ix, y + 46)
            paste(adaptive_masked(gl_full, fit, 48, k, mono=(tbg, tfg)), ix + 48, y + 204)
        d.text((x0 + 20, y + 270), name + " theme - 144 px and 48 px", fill=col, font=f_t)
        ck = checker(162, 162, (90, 96, 100), (60, 64, 68))
        ck.paste(mono162, (0, 0), mono162)
        paste(ck, x0 + 520, y + 46)
        d.text((x0 + 520, y + 216), "raw monochrome layer", fill=col, font=f_t)

    # ---- 4. notification glyph (rendered from drawable/ic_stat_fastmoor.xml)
    y = 1060
    d.text((40, y), "Notification small icon: drawable/ic_stat_fastmoor.xml parsed and rendered (white)", fill=ink, font=f_s)
    strip_y = y + 34
    dark = (16, 19, 22)
    d.rectangle([40, strip_y, 1460, strip_y + 40], fill=dark)
    d.text((52, strip_y + 11), "9:41", fill=(235, 235, 235), font=font(15, True))
    g24 = render_vector(stat_xml, 24)
    paste(g24, 104, strip_y + 8)
    paste(g24, 134, strip_y + 8)
    d.text((172, strip_y + 12), "status bar strip, glyph at 24 px 1:1", fill=(170, 170, 170), font=f_t)
    ty = strip_y + 62
    tiles = [("24 px, 4x nearest", nearest(g24, 4), dark),
             ("36 px (hdpi)", render_vector(stat_xml, 36), dark),
             ("48 px (xhdpi)", render_vector(stat_xml, 48), dark),
             ("72 px (xxhdpi)", render_vector(stat_xml, 72), dark),
             ("96 px on light", render_vector(stat_xml, 96, colour_override=(60, 60, 60)), (240, 240, 240))]
    for i, (lab, im, bgc) in enumerate(tiles):
        bx = 40 + i * 136
        d.rectangle([bx, ty, bx + 120, ty + 120], fill=bgc)
        paste(im, bx + (120 - im.width) // 2, ty + (120 - im.height) // 2)
        d.text((bx, ty + 126), lab, fill=mute, font=f_t)
    # notification shade card
    cx0 = 760
    d.rounded_rectangle([cx0, ty, 1460, ty + 120], radius=22, fill=(232, 235, 235))
    pill = compose([(TEAL, coverage([("nonZero", disc(20, 20, 20))], (1.0, 0.0, 0.0), 40, 40))], 40, 40)
    pill.paste(g24, (8, 8), g24)
    paste(pill, cx0 + 22, ty + 24)
    d.text((cx0 + 78, ty + 22), "Fastmoor", fill=ink, font=f_s)
    d.text((cx0 + 78, ty + 48), "Wireless debugging is on - 192.168.1.42:5555", fill=mute, font=f_t)
    d.text((cx0 + 78, ty + 72), "(notification shade; small icon tinted teal by the app)", fill=mute, font=f_t)

    # ---- 5. in-app mark + raw adaptive layers with safe zones
    y = 1330
    d.text((40, y), "In-app mark (drawable/ic_fastmoor_mark.xml) and raw adaptive layers (xxxhdpi, 432 px shown at 216)",
           fill=ink, font=f_s)
    m96 = render_vector(mark_xml, 96)
    for i, bgc in enumerate([TEAL, (20, 26, 28)]):
        bx = 40 + i * 140
        d.rounded_rectangle([bx, y + 36, bx + 128, y + 164], radius=18, fill=bgc)
        paste(m96, bx + 16, y + 52)
    m48 = render_vector(mark_xml, 48)
    d.rounded_rectangle([320, y + 36, 520, y + 100], radius=12, fill=TEAL)
    paste(m48, 330, y + 44)
    d.text((386, y + 58), "Fastmoor", fill=CREAM, font=f_s)
    d.text((40, y + 172), "96 px on teal / dark surface; 48 px in a header", fill=mute, font=f_t)

    fg = Image.open(os.path.join(res, "mipmap-xxxhdpi", "ic_launcher_foreground.png")).convert("RGBA")
    bg = Image.open(os.path.join(res, "mipmap-xxxhdpi", "ic_launcher_background.png")).convert("RGBA")
    lx = 700
    for i, (title, im) in enumerate([("background", bg), ("foreground", fg), ("fg over bg + zones", None)]):
        bx = lx + i * 250
        if im is not None and title == "foreground":
            tile = checker(216, 216, (92, 98, 102), (66, 71, 75))
            sm = im.resize((216, 216), Image.LANCZOS)
            tile.paste(sm, (0, 0), sm)
        elif im is not None:
            tile = im.resize((216, 216), Image.LANCZOS).convert("RGB")
        else:
            tile = bg.copy()
            tile.paste(fg, (0, 0), fg)
            tile = tile.resize((216, 216), Image.LANCZOS).convert("RGB")
            td = ImageDraw.Draw(tile)
            c = 108
            for diam, colr in [(72, (255, 255, 255)), (66, (255, 120, 120)), (60, (120, 220, 255))]:
                r = diam / 108.0 * 216 / 2
                td.ellipse([c - r, c - r, c + r, c + r], outline=colr, width=1)
        paste(tile, bx, y + 36)
        d.text((bx, y + 258), title, fill=mute, font=f_t)
    d.text((lx, y + 280), "rings: white 72 (visible), red 66 (safe zone), blue 60 (target)", fill=mute, font=f_t)

    out = os.path.join(root, "docs", "icon-preview.png")
    save_png(sheet, out)
    return out


# =========================================================================== main
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    ap.add_argument("--hashes", action="store_true")
    ap.add_argument("--no-preview", action="store_true")
    args = ap.parse_args()
    root = args.root
    res = os.path.join(root, "app", "src", "main", "res")
    written = []

    gl = glyph("full")
    gl_small = glyph("small")
    fit = fit_circle_xf(gl)

    # report fit
    pts = all_points(gl, fit)
    rmax = np.sqrt((pts[:, 0] - 54) ** 2 + (pts[:, 1] - 54) ** 2).max()
    print("foreground glyph: max radius %.2f/108 (diameter %.1f/108), bbox x %.1f..%.1f y %.1f..%.1f"
          % (rmax, 2 * rmax, pts[:, 0].min(), pts[:, 0].max(), pts[:, 1].min(), pts[:, 1].max()))

    for dens, k in DENSITIES:
        legacy_n = int(round(48 * k))
        ad_n = int(round(108 * k))
        mdir = os.path.join(res, "mipmap-" + dens)
        items = [
            ("ic_launcher.png", make_legacy(gl, fit, legacy_n, "square")),
            ("ic_launcher_round.png", make_legacy(gl, fit, legacy_n, "round")),
            ("ic_launcher_background.png", make_background(ad_n)),
            ("ic_launcher_foreground.png", make_foreground(gl, fit, ad_n)),
            ("ic_launcher_monochrome.png", make_monochrome(gl, fit, ad_n)),
        ]
        for name, im in items:
            p = os.path.join(mdir, name)
            save_png(im, p)
            written.append(p)

    any_dir = os.path.join(res, "mipmap-anydpi-v26")
    for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
        p = os.path.join(any_dir, name)
        write_text(p, ADAPTIVE_XML)
        written.append(p)

    # notification small icon: optical-size cut, white only, 24 viewport, 1 unit padding
    xf_stat = fit_box_xf(gl_small, 24.0, 1.0)
    stat_paths = [("#FFFFFFFF", rule, name, transform_cmds(cmds, xf_stat)) for _, rule, name, cmds in gl_small]
    stat_xml = os.path.join(res, "drawable", "ic_stat_fastmoor.xml")
    write_text(stat_xml, vector_xml(
        "Fastmoor notification small icon. Generated by tools/make_icons.py from hand-built "
        "geometry - edit the script, not this file. Pure white silhouette.", 24, 24.0, stat_paths))
    written.append(stat_xml)

    # in-app header mark: full glyph, cream + amber, 48 viewport, 2 unit padding
    xf_mark = fit_box_xf(gl, 48.0, 2.0)
    colour = {"anchor": "#FFF3EBDD", "signal": "#FFF2B544"}
    mark_paths = [(colour[role], rule, name, transform_cmds(cmds, xf_mark)) for role, rule, name, cmds in gl]
    mark_xml = os.path.join(res, "drawable", "ic_fastmoor_mark.xml")
    write_text(mark_xml, vector_xml(
        "Fastmoor in-app mark (cream anchor + amber Wi-Fi arcs, no background; place on a dark "
        "or teal surface). Generated by tools/make_icons.py - edit the script, not this file.",
        48, 48.0, mark_paths))
    written.append(mark_xml)

    if not args.no_preview:
        written.append(build_preview(root, res, gl, fit, stat_xml, mark_xml))

    # measured safe-zone check on the rendered xxxhdpi foreground
    fg = np.asarray(Image.open(os.path.join(res, "mipmap-xxxhdpi", "ic_launcher_foreground.png")))
    n = fg.shape[0]
    yy, xx = np.nonzero(fg[:, :, 3] > 0)
    rr = np.sqrt((xx + 0.5 - n / 2.0) ** 2 + (yy + 0.5 - n / 2.0) ** 2).max() * FRAME / n
    print("measured: farthest non-transparent foreground pixel at r=%.2f/108 (safe zone 33, target 30)" % rr)
    if rr > 33.0:
        print("ERROR: foreground leaves the 66/108 safe zone", file=sys.stderr)
        return 1

    if args.hashes:
        for p in written:
            with open(p, "rb") as f:
                print(hashlib.sha256(f.read()).hexdigest(), os.path.relpath(p, root))
    print("wrote %d files" % len(written))
    return 0


if __name__ == "__main__":
    sys.exit(main())
