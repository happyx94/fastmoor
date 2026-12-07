#!/usr/bin/env python3
"""WCAG contrast check for Fastmoor's UI palette.

Reads `const val (LIGHT|DARK)_<ROLE> = 0xAARRGGBB.toInt()` from ui/Theme.kt (and the anchor-mark colours from
res/drawable/ic_fastmoor_mark.xml), then checks every foreground/background pair the UI actually renders, in both
themes. Thresholds: normal text 4.5, large text (>= 18.66sp bold / 24sp) 3.0, non-text UI (icons, borders,
switch parts, focus rings) 3.0. Exits 1 if any pair fails.

Usage: python3 tools/contrast_check.py [--quiet]
"""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
THEME = os.path.join(ROOT, "app/src/main/java/com/lulabs/fastmoor/ui/Theme.kt")
MARK = os.path.join(ROOT, "app/src/main/res/drawable/ic_fastmoor_mark.xml")
RES = os.path.join(ROOT, "app/src/main/res")

TEXT, LARGE, UI = "text", "large", "ui"
LIMIT = {TEXT: 4.5, LARGE: 3.0, UI: 3.0}

# (foreground role, background role, kind, where it renders)
PAIRS = [
    # Page chrome and plain text
    ("TEXT", "BG", TEXT, "page titles, top bar title/back icon, section text on the page background"),
    ("MUTED", "BG", TEXT, "page captions (Updated…, x of y done), empty-list hints, picker descriptions"),
    ("ACCENT_TEXT", "BG", TEXT, "section labels WHEN/IF/DO, TEXT buttons (New macro, Add trigger) on the page"),
    ("DANGER", "BG", TEXT, "validation errors under fields (name, params) on the page"),
    ("TEXT", "SURFACE", TEXT, "card titles and body text, status rows, log entries"),
    ("MUTED", "SURFACE", TEXT, "card secondary text, trigger lines, notes, NOT pill (off), step numbers"),
    ("ACCENT_TEXT", "SURFACE", TEXT, "TEXT/OUTLINE buttons in cards, If/Then/Else labels, setup step numbers"),
    ("OK", "SURFACE", TEXT, "status values (On/Granted/Paired), setup 'done' states, log *_OK names, success messages"),
    ("WARN", "SURFACE", TEXT, "status values (Not paired, Wireless debugging off), warning messages"),
    ("DANGER", "SURFACE", TEXT, "status 'Missing', log *_FAIL names, DANGER button (Delete) in cards, error messages"),
    ("TEXT", "SURFACE2", TEXT, "code blocks, starter-template rows, neutral badges/chips"),
    ("MUTED", "SURFACE2", TEXT, "starter-template descriptions"),
    ("ACCENT_TEXT", "SURFACE2", TEXT, "starter-template 'Add' action"),
    ("TEXT", "FIELD", TEXT, "text typed into fields, unselected day chips, variable chips"),
    ("MUTED", "FIELD", TEXT, "field hints (placeholder text)"),
    ("TEXT", "ACCENT_CONTAINER", TEXT, "first-run intro card, keeper card title"),
    ("MUTED", "ACCENT_CONTAINER", TEXT, "keeper card secondary text"),
    ("ACCENT_TEXT", "ACCENT_CONTAINER", TEXT, "TONAL buttons, 'Built-in macro' label in the keeper card"),
    ("ON_ACCENT", "ACCENT", TEXT, "FILLED buttons, selected segmented option, selected day chips, NOT pill (on)"),
    ("TEXT", "OK_CONTAINER", TEXT, "keeper state line (OK tone)"),
    ("OK", "OK_CONTAINER", TEXT, "OK badges and status chip"),
    ("WARN", "WARN_CONTAINER", TEXT, "WARN badges (Needs pairing), status chip, keeper line"),
    ("DANGER", "DANGER_CONTAINER", TEXT, "BAD badges (Needs permission), status chip, keeper line"),
    # Bottom navigation (surface)
    ("MUTED", "SURFACE", TEXT, "bottom-nav labels (unselected, 12sp)"),
    ("TEXT", "SURFACE", TEXT, "bottom-nav label (selected)"),
    ("MUTED", "SURFACE", UI, "bottom-nav icons (unselected)"),
    ("ACCENT_TEXT", "ACCENT_CONTAINER", UI, "bottom-nav icon in the selected pill"),
    # Non-text UI
    ("OUTLINE", "SURFACE", UI, "field borders, OUTLINE button border, switch track outline, NOT pill border, setup 'not done' ring"),
    ("OUTLINE", "BG", UI, "field borders on the page (search, param forms), radio rings, segmented outline"),
    ("OUTLINE", "FIELD", UI, "field border against the field fill"),
    ("OUTLINE", "ACCENT_CONTAINER", UI, "keeper switch track outline (off) on the keeper card"),
    ("OUTLINE", "SURFACE2", UI, "switch knob (off) on its track"),
    ("ACCENT", "SURFACE", UI, "switch track (on), focused field ring, radio dot, if-block rail"),
    ("ACCENT", "BG", UI, "focused field ring and radio dot on the page"),
    ("ACCENT", "ACCENT_CONTAINER", UI, "keeper switch track (on)"),
    ("ACCENT", "FIELD", UI, "focused field ring against the field fill"),
    ("ON_ACCENT", "ACCENT", UI, "switch knob (on)"),
    ("OK", "SURFACE", UI, "status dots, setup check circle"),
    ("WARN", "SURFACE", UI, "status dots"),
    ("DANGER", "SURFACE", UI, "status dots"),
    ("SURFACE", "OK", UI, "tick inside the setup check circle"),
    ("OK", "OK_CONTAINER", UI, "status-chip dot (OK)"),
    ("WARN", "WARN_CONTAINER", UI, "status-chip dot (WARN)"),
    ("DANGER", "DANGER_CONTAINER", UI, "status-chip dot (BAD)"),
    ("MUTED", "SURFACE2", UI, "status-chip dot (neutral)"),
    ("ACCENT_TEXT", "SURFACE2", UI, "copy icon in code blocks"),
    ("ACCENT_TEXT", "SURFACE", UI, "refresh/copy icons, info icon, glyphs in TEXT buttons"),
    ("ACCENT_TEXT", "BG", UI, "refresh/copy icon buttons in page headers"),
    ("TEXT", "BG", UI, "top-bar back/close icons"),
    ("MUTED", "BG", UI, "search icon, chevrons, clear-log icon"),
    ("MUTED", "FIELD", UI, "dropdown chevron in time fields, search icon in the field"),
    ("CREAM", "MARK_TILE", UI, "anchor mark (cream) on its teal tile"),
    ("AMBER", "MARK_TILE", UI, "anchor mark arcs (amber) on its teal tile"),
    # Phase 2 (actions lane): home-screen widgets. Fixed brand colours (same in both themes), read from res/.
    ("WIDGET_TEXT", "WIDGET_BG", TEXT, "widget macro name (1x1 12sp medium, 2x1 15sp medium) on the teal widget"),
    ("WIDGET_SUB", "WIDGET_BG", TEXT, "2x1 widget state line (Tap to run / Running… / Off in Fastmoor), 12sp"),
    ("CREAM", "WIDGET_BG", UI, "anchor mark (cream) on the widget background"),
    ("AMBER", "WIDGET_BG", UI, "anchor mark arcs (amber) on the widget background"),
]


def parse_theme():
    src = open(THEME, encoding="utf-8").read()
    pal = {"LIGHT": {}, "DARK": {}}
    for theme, role, hexv in re.findall(r"const\s+val\s+(LIGHT|DARK)_([A-Z0-9_]+)\s*=\s*0x([0-9A-Fa-f]{8})\.toInt\(\)", src):
        pal[theme][role] = int(hexv, 16)
    return pal


def parse_mark():
    try:
        cols = [int(c, 16) for c in re.findall(r'Color="#([0-9A-Fa-f]{8})"', open(MARK, encoding="utf-8").read())]
    except OSError:
        cols = []
    cream = next((c for c in cols if (c & 0xFFFFFF) == 0xF3EBDD), 0xFFF3EBDD)
    amber = next((c for c in cols if (c & 0xFFFFFF) == 0xF2B544), 0xFFF2B544)
    return cream, amber


def parse_widget():
    """Widget colours: background from drawable/widget_bg.xml, text colours from layout/widget_*.xml (by view id)."""
    roles = {}
    try:
        m = re.search(r'android:color="#([0-9A-Fa-f]{8})"', open(os.path.join(RES, "drawable/widget_bg.xml"), encoding="utf-8").read())
        if m:
            roles["WIDGET_BG"] = int(m.group(1), 16)
        for name in ("widget_small.xml", "widget_wide.xml"):
            src = open(os.path.join(RES, "layout", name), encoding="utf-8").read()
            for vid, col in re.findall(r'android:id="@\+id/(widget_label|widget_sub)"[^>]*?android:textColor="#([0-9A-Fa-f]{8})"', src, re.S):
                role = "WIDGET_TEXT" if vid == "widget_label" else "WIDGET_SUB"
                c = int(col, 16)
                # Keep the worst (lowest-luminance-difference) colour if the two layouts differ.
                if role in roles and roles[role] != c and "WIDGET_BG" in roles:
                    if ratio(c, roles["WIDGET_BG"]) >= ratio(roles[role], roles["WIDGET_BG"]):
                        continue
                roles[role] = c
    except OSError:
        pass
    return roles


def lum(argb):
    def ch(v):
        v /= 255.0
        return v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4
    r, g, b = (argb >> 16) & 255, (argb >> 8) & 255, argb & 255
    return 0.2126 * ch(r) + 0.7152 * ch(g) + 0.0722 * ch(b)


def ratio(a, b):
    la, lb = lum(a), lum(b)
    hi, lo = max(la, lb), min(la, lb)
    return (hi + 0.05) / (lo + 0.05)


def main():
    quiet = "--quiet" in sys.argv
    pal = parse_theme()
    cream, amber = parse_mark()
    fails = 0
    lowest = {}
    for theme in ("LIGHT", "DARK"):
        roles = dict(pal[theme])
        roles["CREAM"], roles["AMBER"] = cream, amber
        roles.update(parse_widget())
        missing = sorted({r for f, b, _, _ in PAIRS for r in (f, b)} - set(roles))
        if missing:
            print(f"[{theme}] missing roles in Theme.kt: {', '.join(missing)}")
            fails += len(missing)
            continue
        for alpha_role, v in roles.items():
            if (v >> 24) & 255 != 255:
                print(f"[{theme}] {alpha_role} is not opaque; ratios assume opaque colours")
        print(f"== {theme} ==")
        seen = set()
        for fg, bg, kind, where in PAIRS:
            key = (fg, bg, kind)
            if key in seen:
                continue
            seen.add(key)
            r = ratio(roles[fg], roles[bg])
            ok = r >= LIMIT[kind]
            fails += 0 if ok else 1
            lo = lowest.get((theme, kind))
            if lo is None or r < lo[0]:
                lowest[(theme, kind)] = (r, f"{fg} on {bg}")
            if not quiet or not ok:
                print(f"  {'PASS' if ok else 'FAIL'} {r:5.2f} (min {LIMIT[kind]:.1f} {kind:5}) {fg:16} #{roles[fg] & 0xFFFFFF:06X} on "
                      f"{bg:16} #{roles[bg] & 0xFFFFFF:06X}  — {where}")
    print("\nLowest per theme:")
    for theme in ("LIGHT", "DARK"):
        for kind in (TEXT, UI):
            if (theme, kind) in lowest:
                r, what = lowest[(theme, kind)]
                print(f"  {theme:5} {kind:4}: {r:.2f}  ({what})")
    print("\nRESULT:", "PASS" if fails == 0 else f"FAIL ({fails} pair(s) below threshold)")
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
