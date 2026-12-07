#!/usr/bin/env python3
"""Post-processing for the Fastmoor emulator CI (stdlib only).

  summarize.py events <outdir>        -> <outdir>/events.txt: every `Fastmoor: EVT` line from all logcat captures,
                                         de-duplicated (streams and -d snapshots overlap) and time-sorted
  summarize.py crash <outdir>         -> prints one line "fatal=N anr=N evt_crash=N crash_buffer=N bg_task_failed=N"
                                         and writes <outdir>/crash-report.txt with every matching excerpt
  summarize.py json <outdir> <api>    -> <outdir>/summary.json from results.tsv + dumps/device.txt + crash counts
  summarize.py trace <logcat-file> [--stim TAG] [--trigger TYPE] [--macro NAME]
        -> one line: machine fields first (tr_stim tr_trig tr_run tr_skip tr_s2t tr_t2r tr_s2r tr_dur tr_actions tr_logs),
           then " || " and the brief EVT lines (TRIGGER, MACRO_RUN/MACRO_SKIP and every EVT the run's thread logged).
           All deltas are DEVICE logcat-clock ms: STIM marker (`log -t FastmoorCI "STIM <tag>"` sent in the same adb shell
           call as the stimulus) -> first TRIGGER of TYPE -> MACRO_RUN name=NAME -> last line of that run.
  summarize.py gaps <logcat-file> <ERE>  -> device-clock ms between successive lines matching ERE ("t1 t2 …" + gaps)
"""
import glob
import json
import os
import re
import sys

PKG = "com.lulabs.fastmoor"
EVT = re.compile(r"\sFastmoor\s*: EVT ")
TS = re.compile(r"^(\d\d-\d\d \d\d:\d\d:\d\d\.\d{3})")


def captures(out):
    files = sorted(glob.glob(os.path.join(out, "logcat", "*.txt")))
    return [f for f in files if os.path.isfile(f)]


def lines(path):
    with open(path, encoding="utf-8", errors="replace") as fh:
        for ln in fh:
            yield ln.rstrip("\r\n")


def events(out):
    seen, rows = set(), []
    for f in captures(out):
        for ln in lines(f):
            if EVT.search(ln) and ln not in seen:
                seen.add(ln)
                m = TS.match(ln)
                rows.append((m.group(1) if m else "", ln))
    rows.sort(key=lambda r: r[0])  # stable: same-ms lines keep capture order
    with open(os.path.join(out, "events.txt"), "w", encoding="utf-8") as fh:
        for _, ln in rows:
            fh.write(ln + "\n")
    return [ln for _, ln in rows]


def crash(out):
    fatal, anr, evtc, cbuf, bgf = {}, {}, {}, {}, {}
    for f in captures(out):
        ls = list(lines(f))
        is_crash_buf = "crash" in os.path.basename(f)
        for i, ln in enumerate(ls):
            if "FATAL EXCEPTION" in ln:
                window = ls[i + 1:i + 4]
                if any(f"Process: {PKG}" in w for w in window):
                    fatal.setdefault(ln, "\n".join(ls[i:i + 25]))
            if f"ANR in {PKG}" in ln:
                anr.setdefault(ln, "\n".join(ls[i:i + 12]))
            if EVT.search(ln) and ": EVT CRASH" in ln:
                evtc.setdefault(ln, ln)
            if is_crash_buf and f"Process: {PKG}" in ln:
                cbuf.setdefault(ln, "\n".join(ls[max(0, i - 1):i + 20]))
            if re.search(r"\sFastmoor\s*: bg task failed", ln):
                bgf.setdefault(ln, "\n".join(ls[i:i + 8]))
    with open(os.path.join(out, "crash-report.txt"), "w", encoding="utf-8") as fh:
        for title, d in (("FATAL EXCEPTION (Process: %s)" % PKG, fatal), ("ANR in %s" % PKG, anr),
                         ("EVT CRASH", evtc), ("logcat -b crash entries", cbuf), ("bg task failed (caught)", bgf)):
            fh.write(f"===== {title}: {len(d)}\n")
            for v in d.values():
                fh.write(v + "\n-----\n")
    return {"fatal": len(fatal), "anr": len(anr), "evt_crash": len(evtc), "crash_buffer": len(cbuf),
            "bg_task_failed": len(bgf)}


def read_results(out):
    rows = []
    p = os.path.join(out, "results.tsv")
    if os.path.isfile(p):
        for ln in lines(p):
            if not ln.strip():
                continue
            parts = (ln.split("\t") + ["", "", "", ""])[:4]
            rows.append({"check": parts[0], "status": parts[1], "measured": parts[2], "notes": parts[3]})
    return rows


def device(out):
    d = {}
    p = os.path.join(out, "dumps", "device.txt")
    if os.path.isfile(p):
        for ln in lines(p):
            if "=" in ln:
                k, v = ln.split("=", 1)
                d[k.strip()] = v.strip()
    return d


LC = re.compile(r"^(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d{3})\s+(\d+)\s+(\d+)\s+([VDIWEFA])\s+(.*?)\s*: (.*)$")


def parse_logcat(path):
    rows = []
    for ln in lines(path):
        m = LC.match(ln)
        if not m:
            continue
        mo, d, h, mi, s, ms, pid, tid, lvl, tag, msg = m.groups()
        t = ((((int(mo) * 31 + int(d)) * 24 + int(h)) * 60 + int(mi)) * 60 + int(s)) * 1000 + int(ms)
        rows.append({"t": t, "pid": pid, "tid": tid, "tag": tag.strip(), "msg": msg, "hms": f"{h}:{mi}:{s}.{ms}"})
    return rows


def is_evt(r, name=None):
    if r["tag"] != "Fastmoor" or not r["msg"].startswith("EVT "):
        return False
    if name is None:
        return True
    return r["msg"] == f"EVT {name}" or r["msg"].startswith(f"EVT {name} ")


def has_kv(r, k, v):
    return re.search(r"(^| )" + re.escape(f"{k}={v}") + r"( |$)", r["msg"]) is not None


def trace(path, stim=None, trig=None, macro=None):
    rows = parse_logcat(path)
    i0, st = 0, None
    if stim:
        for i, r in enumerate(rows):
            if r["tag"] == "FastmoorCI" and r["msg"].strip() == f"STIM {stim}":
                i0, st = i, r
    tr = run = skip = None
    if trig:
        for r in rows[i0:]:
            if is_evt(r, "TRIGGER") and has_kv(r, "type", trig):
                tr = r
                break
    body = []
    if macro:
        for j in range(i0, len(rows)):
            r = rows[j]
            if is_evt(r, "MACRO_RUN") and has_kv(r, "name", macro):
                run = r
                for r2 in rows[j + 1:]:
                    if r2["pid"] == r["pid"] and r2["tid"] == r["tid"] and is_evt(r2):
                        if is_evt(r2, "MACRO_RUN") or is_evt(r2, "MACRO_SKIP"):
                            break
                        body.append(r2)
                break
            if is_evt(r, "MACRO_SKIP") and has_kv(r, "name", macro):
                skip = r
                break
    def d(a, b):
        return str(b["t"] - a["t"]) if a and b else "-"
    acts = []
    logs = []
    for r in body:
        if is_evt(r, "ACTION"):
            m1 = re.search(r"type=(\S+)", r["msg"])
            m2 = re.search(r"ok=(\S+)", r["msg"])
            acts.append(f"{m1.group(1) if m1 else '?'}:{m2.group(1) if m2 else '?'}")
        if is_evt(r, "LOG"):
            m1 = re.search(r"text=(\S*)", r["msg"])
            logs.append(m1.group(1) if m1 else "")
    last = body[-1] if body else run
    sk = "-"
    if skip:
        m = re.search(r"reason=(\S+)", skip["msg"])
        sk = m.group(1) if m else "?"
    head = (f"tr_stim={1 if st else 0} tr_trig={1 if tr else 0} tr_run={1 if run else 0} tr_skip={sk} "
            f"tr_s2t={d(st, tr)} tr_t2r={d(tr, run or skip)} tr_s2r={d(st, run or skip)} tr_dur={d(run, last)} "
            f"tr_actions={','.join(acts) or '-'} tr_logs={';'.join(logs) or '-'}")
    shown = [x for x in (tr, run, skip) if x] + body
    brief = " | ".join(f"{r['hms']} {r['msg']}" for r in shown)
    return head + " || " + brief


def gaps(path, rx):
    r = re.compile(rx)
    ts = [x for x in parse_logcat(path) if r.search(x["tag"] + ": " + x["msg"])]
    g = [ts[i]["t"] - ts[i - 1]["t"] for i in range(1, len(ts))]
    return f"n={len(ts)} times={','.join(x['hms'] for x in ts) or '-'} gaps_ms={','.join(map(str, g)) or '-'}"


def main():
    a = sys.argv[1:]
    if len(a) < 2:
        print(__doc__)
        return 2
    cmd, out = a[0], a[1]
    if cmd == "trace":
        rest = a[2:]
        kw = {}
        for flag, key in (("--stim", "stim"), ("--trigger", "trig"), ("--macro", "macro")):
            if flag in rest:
                kw[key] = rest[rest.index(flag) + 1]
        print(trace(out, **kw))
        return 0
    if cmd == "gaps":
        print(gaps(out, a[2]))
        return 0
    if cmd == "events":
        ev = events(out)
        print(f"events={len(ev)}")
        return 0
    if cmd == "crash":
        c = crash(out)
        print(" ".join(f"{k}={v}" for k, v in c.items()))
        return 0
    if cmd == "json":
        api = a[2] if len(a) > 2 else ""
        rows = read_results(out)
        ev = events(out)
        engine_names = ("APP_START", "SERVICE_START", "TRIGGER", "MACRO_RUN", "BOOT")
        engine_seen = sorted({n for ln in ev for n in engine_names if f": EVT {n} " in ln + " "})
        counts = {s: sum(1 for r in rows if r["status"] == s) for s in ("PASS", "FAIL", "SKIP")}
        js = {
            "api": int(api) if api.isdigit() else api,
            "device": device(out),
            "counts": counts,
            "ok": counts["FAIL"] == 0 and bool(rows),
            "checks": rows,
            "crash": crash(out),
            "events_total": len(ev),
            "engine_events_seen": engine_seen,
            "engine_stub_suspected": not engine_seen,
        }
        with open(os.path.join(out, "summary.json"), "w", encoding="utf-8") as fh:
            json.dump(js, fh, indent=2)
        print(json.dumps(js["counts"]), "engine_stub_suspected=" + str(js["engine_stub_suspected"]).lower())
        return 0
    if cmd == "matrix":  # matrix <run_dir> [width] → markdown: one row per check, one column per API (status + measured)
        run = a[1]
        width = int(a[2]) if len(a) > 2 else 160
        apis, table, order = [], {}, []
        for d in sorted(os.listdir(run)):
            m = re.match(r"e2e-api(\d+)$", d)
            if not m or not os.path.isfile(os.path.join(run, d, "results.tsv")):
                continue
            api = m.group(1); apis.append(api)
            for r in read_results(os.path.join(run, d)):
                if r["check"] not in table:
                    table[r["check"]] = {}; order.append(r["check"])
                table[r["check"]][api] = r
        def cell(r):
            if not r:
                return "—"
            txt = (r.get("measured") or "") if r["status"] != "SKIP" else (r.get("notes") or r.get("measured") or "")
            txt = re.sub(r"\s+", " ", txt).replace("|", "\\|")
            return f"**{r['status']}** {txt[:width]}"
        print("| check | " + " | ".join(f"API {x}" for x in apis) + " |")
        print("|---|" + "---|" * len(apis))
        for c in order:
            print(f"| {c} | " + " | ".join(cell(table[c].get(x)) for x in apis) + " |")
        tot = {x: {s: sum(1 for c in order if table[c].get(x, {}).get("status") == s) for s in ("PASS", "FAIL", "SKIP")} for x in apis}
        print("\n" + " · ".join(f"API {x}: {t['PASS']} PASS / {t['FAIL']} FAIL / {t['SKIP']} SKIP" for x, t in tot.items()))
        return 0
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main())
