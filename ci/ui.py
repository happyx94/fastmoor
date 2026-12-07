#!/usr/bin/env python3
"""uiautomator XML helpers for the Fastmoor emulator CI (stdlib only).

  ui.py find <xml> <regex> [--exact] [--clickable] [--avoid-checkable] [--index N]
        -> "x y" (center of the first match, or of its nearest clickable ancestor with --clickable); exit 1 if none.
           Matches text and content-desc, case-insensitive. --exact = whole (stripped) string must match.
  ui.py all <xml> <regex> [--exact]      -> one line per match: x y enabled checked class text
  ui.py checked <xml> <regex> [--exact]  -> "true" / "false" (checked attr of the match, or of a checkable
                                            node inside/around it); exit 1 if no match
  ui.py texts <xml>                      -> every non-empty text / content-desc with bounds (debug)
  ui.py pairinfo <xml>                   -> "<6-digit code> <ip> <port>" from the "Pair with device" dialog; exit 1 if absent
  ui.py addr <xml>                       -> first "ip:port" text on screen as "<ip> <port>"; exit 1 if none
  ui.py findclass <xml> <class-regex>    -> "x y" center of the first node whose class matches (e.g. EditText)
  ui.py rawluma <screencap.raw>          -> mean luma 0-255 of a RAW `screencap` dump (light vs dark check)
"""
import re
import sys
import xml.etree.ElementTree as ET

BOUNDS = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")
ADDR = re.compile(r"^\s*(\d{1,3}(?:\.\d{1,3}){3}):(\d{2,5})\s*$")
CODE = re.compile(r"^\s*(\d{6})\s*$")


def load(path):
    data = open(path, encoding="utf-8", errors="replace").read()
    i = data.find("<hierarchy")
    j = data.rfind("</hierarchy>")
    if i < 0 or j < 0:
        raise SystemExit(f"ui.py: no <hierarchy> in {path}")
    root = ET.fromstring(data[i:j + len("</hierarchy>")])
    parent = {}
    for p in root.iter():
        for c in p:
            parent[c] = p
    return root, parent


def box(n):
    m = BOUNDS.match(n.get("bounds", ""))
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    if x2 <= x1 or y2 <= y1:
        return None
    return x1, y1, x2, y2


def center(b):
    return (b[0] + b[2]) // 2, (b[1] + b[3]) // 2


def labels(n):
    out = []
    for k in ("text", "content-desc"):
        v = (n.get(k) or "").strip()
        if v:
            out.append(v)
    return out


def matches(root, rx, exact):
    r = re.compile(rx, re.I)
    res = []
    for n in root.iter("node"):
        b = box(n)
        if b is None:
            continue
        for lab in labels(n):
            if (r.fullmatch(lab) if exact else r.search(lab)):
                res.append(n)
                break
    # Prefer enabled nodes, keep document order otherwise.
    res.sort(key=lambda n: 0 if n.get("enabled", "true") == "true" else 1)
    return res


def clickable_ancestor(n, parent):
    cur = n
    while cur is not None:
        if cur.get("clickable") == "true" and box(cur):
            return cur
        cur = parent.get(cur)
    return n


def opt(args, name):
    if name in args:
        args.remove(name)
        return True
    return False


def optval(args, name, default):
    if name in args:
        i = args.index(name)
        v = args[i + 1]
        del args[i:i + 2]
        return v
    return default


def main():
    a = sys.argv[1:]
    if len(a) < 2:
        print(__doc__)
        return 2
    cmd, path = a[0], a[1]
    rest = a[2:]
    exact = opt(rest, "--exact")
    clickable = opt(rest, "--clickable")
    avoid_checkable = opt(rest, "--avoid-checkable")
    index = int(optval(rest, "--index", "0"))
    root, parent = load(path)

    if cmd == "find":
        ms = matches(root, rest[0], exact)
        if avoid_checkable:  # e.g. never hit the Wireless debugging Switch when we want its row title
            ms = [n for n in ms if n.get("checkable") != "true"]
        if len(ms) <= index:
            return 1
        n = ms[index]
        if clickable:
            n = clickable_ancestor(n, parent)
        x, y = center(box(n))
        sys.stderr.write(f"ui.py: matched {labels(ms[index])!r} enabled={ms[index].get('enabled')} at {x},{y}\n")
        print(x, y)
        return 0
    if cmd == "all":
        ms = matches(root, rest[0], exact)
        for n in ms:
            x, y = center(box(n))
            print(x, y, n.get("enabled"), n.get("checked"), n.get("class"), "|".join(labels(n)))
        return 0 if ms else 1
    if cmd == "checked":
        ms = matches(root, rest[0], exact)
        if not ms:
            return 1
        # prefer a match that is itself checkable (e.g. a Switch whose content-desc repeats a TextView's label)
        for m in ms:
            if m.get("checkable") == "true":
                print(m.get("checked", "false"))
                return 0
        n = ms[0]
        cands = [n] + list(n.iter("node"))
        p = parent.get(n)
        if p is not None:
            cands += list(p.iter("node"))
        for c in cands:
            if c.get("checkable") == "true":
                print(c.get("checked", "false"))
                return 0
        print(n.get("checked", "false"))
        return 0
    if cmd == "texts":
        for n in root.iter("node"):
            labs = labels(n)
            if labs:
                print(n.get("bounds"), n.get("class"), "enabled=" + str(n.get("enabled")),
                      "checked=" + str(n.get("checked")), "|".join(labs))
        return 0
    if cmd == "pairinfo":
        codes, addrs = [], []
        for n in root.iter("node"):
            b = box(n)
            if b is None:
                continue
            for lab in labels(n):
                if CODE.match(lab):
                    codes.append((CODE.match(lab).group(1), b))
                m = ADDR.match(lab)
                if m:
                    addrs.append((m.group(1), m.group(2), b))
        if not codes or not addrs:
            return 1
        code, cb = codes[0]
        cy = center(cb)[1]
        ip, port, _ = min(addrs, key=lambda t: abs(center(t[2])[1] - cy))
        print(code, ip, port)
        return 0
    if cmd == "addr":
        for n in root.iter("node"):
            if box(n) is None:
                continue
            for lab in labels(n):
                m = ADDR.match(lab)
                if m:
                    print(m.group(1), m.group(2))
                    return 0
        return 1
    if cmd == "findclass":  # center of the first node whose class matches the regex
        r = re.compile(rest[0])
        for n in root.iter("node"):
            if r.search(n.get("class", "")) and box(n):
                x, y = center(box(n))
                print(x, y)
                return 0
        return 1
    print(__doc__)
    return 2


def rawluma(path):
    """Mean Rec.601 luma (0-255) of an `adb exec-out screencap` RAW dump (header w,h,fmt[,colorspace] + RGBA)."""
    import struct
    data = open(path, "rb").read()
    if len(data) < 16:
        return None
    w, h, _f = struct.unpack_from("<III", data, 0)
    hdr = len(data) - w * h * 4
    if w == 0 or h == 0 or hdr < 12 or hdr > 64:
        return None
    tot = n = 0
    step = 4 * 7  # sample every 7th pixel
    for i in range(hdr, len(data) - 3, step):
        r, g, b = data[i], data[i + 1], data[i + 2]
        tot += 0.299 * r + 0.587 * g + 0.114 * b
        n += 1
    return f"{tot / n:.1f} ({w}x{h})"


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "rawluma":
        v = rawluma(sys.argv[2])
        print(v if v else "unreadable")
        sys.exit(0 if v else 1)
    sys.exit(main())
