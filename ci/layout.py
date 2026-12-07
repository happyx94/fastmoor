#!/usr/bin/env python3
"""Layout measurements for the Fastmoor CI layout lane (APP BUG 8 guard). Stdlib only.

  layout.py macros <xml> [name-prefix]  -> one line of key=value:
        tab_top        top edge of the bottom tab bar (min y1 of the '<Name> tab' nodes)
        cards          number of macro cards on screen (nodes with content-desc 'Run <name>')
        last           name of the lowest card on screen ('' if none)
        card           bounds x1,y1,x2,y2 of that card (clickable ancestor of its Run button)
        name_xy        centre of the card's name text (tap target), '' if the name is not on screen
        gap            tab_top - card bottom (>= 0 means the whole card is above the tab bar)
        sig            signature of the lowest card (for 'did the scroll move' checks)
  layout.py page <xml>     -> tab_top, lowest = y2 of the lowest on-screen Fastmoor node above/into the tab bar,
                              gap = tab_top - lowest, lowest_text = its text (debug), sig
"""
import re
import sys
import xml.etree.ElementTree as ET

PKG = "com.lulabs.fastmoor"
B = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")


def load(path):
    data = open(path, encoding="utf-8", errors="replace").read()
    i, j = data.find("<hierarchy"), data.rfind("</hierarchy>")
    root = ET.fromstring(data[i:j + len("</hierarchy>")])
    parent = {c: p for p in root.iter() for c in p}
    return root, parent


def box(n):
    m = B.match(n.get("bounds", ""))
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1, y1, x2, y2) if x2 > x1 and y2 > y1 else None


def tab_top(root):
    ys = [box(n)[1] for n in root.iter("node")
          if n.get("package") == PKG and re.fullmatch(r"(Macros|Status|Log|Setup) tab", n.get("content-desc") or "") and box(n)]
    return min(ys) if ys else -1


def macros(path, prefix=""):
    root, parent = load(path)
    tt = tab_top(root)
    runs = []
    for n in root.iter("node"):
        d = n.get("content-desc") or ""
        b = box(n)
        if n.get("package") == PKG and d.startswith("Run ") and b:
            runs.append((b[3], d[4:], n))
    if not runs:
        print(f"tab_top={tt} cards=0 last= card= last_h= ref_h= name_xy= gap= sig=none")
        return
    runs.sort(key=lambda r: r[0])

    def card_of(run):
        c = parent.get(run)
        while c is not None and not (c.get("clickable") == "true" and c.get("class", "").endswith("LinearLayout")):
            c = parent.get(c)
        return c

    # uiautomator bounds are clipped to what is visible, so a card cut off by the content edge still "ends above" the tab
    # bar. Compare the last card's height with the other (fully visible, same-shape) cards instead.
    heights = []
    same = runs[-1][1].startswith(prefix) if prefix else False
    for _, nm, r in runs[:-1]:
        if same and not nm.startswith(prefix):
            continue  # compare like with like: the CI's identical ci_ov cards
        c = card_of(r)
        b = box(c) if c is not None else None
        if b:
            heights.append(b[3] - b[1])
    ref_h = max(heights) if heights else ""
    _, name, run = runs[-1]
    card = card_of(run)
    cb = box(card) if card is not None else None
    nxy = ""
    if card is not None:
        for n in card.iter("node"):
            if (n.get("text") or "") == name and box(n):
                b = box(n)
                nxy = f"{(b[0] + b[2]) // 2},{(b[1] + b[3]) // 2}"
                break
    cbs = ",".join(map(str, cb)) if cb else ""
    gap = (tt - cb[3]) if cb and tt >= 0 else ""
    last_h = (cb[3] - cb[1]) if cb else ""
    print(f"tab_top={tt} cards={len(runs)} last={name} card={cbs} last_h={last_h} ref_h={ref_h} name_xy={nxy} gap={gap} sig={name}@{cbs}")


def page(path):
    root, _ = load(path)
    tt = tab_top(root)
    low, txt = -1, ""
    for n in root.iter("node"):
        b = box(n)
        if not b or n.get("package") != PKG:
            continue
        if re.fullmatch(r"(Macros|Status|Log|Setup)( tab)?", (n.get("content-desc") or n.get("text") or "")):
            continue
        if tt >= 0 and b[1] >= tt:
            continue  # the tab bar itself
        t = (n.get("text") or n.get("content-desc") or "").strip()
        if not t:
            continue
        if b[3] > low:
            low, txt = b[3], t
    gap = (tt - low) if tt >= 0 and low >= 0 else ""
    print(f"tab_top={tt} lowest={low} gap={gap} sig={low}:{txt[:40].replace(' ', '_')} lowest_text={txt[:60].replace(' ', '_')}")


if __name__ == "__main__":
    {"macros": macros, "page": page}[sys.argv[1]](*sys.argv[2:])
