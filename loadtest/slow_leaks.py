#!/usr/bin/env python3
"""What grew in the running JVM since it started, from its GC log and the snapshots audit.sh kept of it.

Usage, from the checkout's root: slow_leaks.py <kept-dir>
<kept-dir> holds one folder per snapshot of this process, named by its UTC time, the newest being this run's.

Arithmetic only — every verdict belongs to the reader of the digest.
"""
import re
import statistics
import sys
from itertools import combinations, pairwise
from pathlib import Path

from audit_digest import FIELDS, changed_entries, histogram, mb, owner, snapshot, table

WARM_UP_H = 1
JUDGED_H = 24  # one cache filling up reads as a steep climb over a few hours
MAX_ROWS = 12
LIVE = re.compile(r"^\[[^\]]+\]\[([\d.]+)s\].* O:\s+Live:\s+-\s+(\d+)M")
METASPACE = re.compile(r"^\[[^\]]+\]\[([\d.]+)s\].* O: Metaspace: (\d+)M used")
MAX_HEAP = re.compile(r" O: Max Capacity: (\d+)M")
STARTED = "Initializing The Z Garbage Collector"


# ─── The GC log ───

def gc_readings(until_h):
    """The live heap and metaspace after each full collection of this process, as (hours up, MB).

    A start rotates the log, so the files can also hold earlier processes, each opening with STARTED.
    """
    logs = sorted((p.read_text(errors="replace") for p in Path("logs").glob("gc.log*")), key=lambda t: t[:30])
    live, metaspace, max_heap, whole = [], [], None, False
    for line in (line for log in logs for line in log.splitlines()):
        if STARTED in line:
            live, metaspace, whole = [], [], True
        elif m := LIVE.match(line):
            live.append((float(m[1]) / 3600, int(m[2])))
        elif m := METASPACE.match(line):
            metaspace.append((float(m[1]) / 3600, int(m[2])))
        elif m := MAX_HEAP.search(line):
            max_heap = int(m[1])
    return [r for r in live if r[0] <= until_h], [r for r in metaspace if r[0] <= until_h], max_heap, whole


def slope(points):
    """Median of the slopes between every two points, which one step or spike does not move as a fit would."""
    return statistics.median((b[1] - a[1]) / (b[0] - a[0]) for a, b in combinations(points, 2))


def gc_section(until_h):
    live, metaspace, max_heap, whole = gc_readings(until_h)
    out = ["## Live heap since the JVM started (GC log, full collections)", "",
           f"Up {until_h:.1f} h, sleep left out. Readings: {len(live)}, the first {WARM_UP_H} h left out below."]
    if until_h < JUDGED_H:
        out.append(f"**Under {JUDGED_H} h: too short to rule a slow leak in or out.**")
    if not whole:
        out.append("The log no longer reaches back to the start.")
    hourly = {}
    for hour, used in live:
        if hour >= WARM_UP_H:
            hourly.setdefault(int(hour), []).append(used)
    floors = [(h, min(v)) for h, v in sorted(hourly.items())]
    if len(floors) < 2:
        return [*out, "", "Too short a run to show a trend.", ""]

    width = -(-(floors[-1][0] + 1 - floors[0][0]) // MAX_ROWS)
    rows = []
    for start in range(floors[0][0], floors[-1][0] + 1, width):
        used = [v for h in range(start, start + width) for v in hourly.get(h, [])]
        meta = [v for h, v in metaspace if start <= h < start + width]
        if used:
            rows.append((f"{start}–{start + width}", len(used), min(used), max(used), min(meta) if meta else "?"))
    out += ["", table(("hours up", "readings", "lowest live MB", "highest live MB", "metaspace MB"), rows), ""]

    for label, points in (("whole run", floors), ("second half", floors[len(floors) // 2:])):
        if len(points) > 1:
            per_day, span = slope(points) * 24, points[-1][0] - points[0][0]
            line = (f"- {label}: lowest live heap {points[0][1]} → {points[-1][1]} MB over {span} h, "
                    f"{per_day:+.0f} MB/day")
            if max_heap and per_day >= 1 and span >= JUDGED_H:
                days = (max_heap - points[-1][1]) / per_day
                line += f"; at that rate it meets the {max_heap} MB limit in {days:.0f} days"
            out.append(line + ".")
    return [*out, ""]


# ─── Kept snapshots ───

def hours_up(tag):
    return float(re.search(r"([\d.]+) s", Path(f"{tag}.uptime.txt").read_text())[1]) / 3600


def process_tree(tag, root):
    """Memory in MB and name by pid, for the JVM and everything it started."""
    rows, children = {}, {}
    for line in Path(f"{tag}.processes.txt").read_text(errors="replace").splitlines():
        pid, parent, used, name = (*line.split(None, 3), "?")[:4]
        m = re.match(r"(\d+)([KMG])", used)
        rows[pid] = (mb(m[1], m[2]) if m else 0.0, name.strip())
        children.setdefault(parent, []).append(pid)
    tree, todo = {}, [root]
    while todo:
        pid = todo.pop()
        if pid in rows and pid not in tree:
            tree[pid] = rows[pid]
            todo += children.get(pid, [])
    return tree


def snapshots_section(kept, tags):
    root = kept.name.split("-", 1)[0]
    paths = {t: str(kept / t / "baseline") for t in tags}
    hours = {t: hours_up(paths[t]) for t in tags}
    # A snapshot of a JVM still warming up would report its warm-up as growth.
    tags = [t for t in tags[:-1] if hours[t] >= WARM_UP_H] + tags[-1:]
    histos = {t: histogram(paths[t]) for t in tags}
    trees = {t: process_tree(paths[t], root) for t in tags}
    last = tags[-1]

    out = ["## Kept snapshots of this process", "",
           table(("snapshot", "hours up"), [(t, f"{hours[t]:.1f}") for t in tags]), ""]
    busiest = sorted((n for n in histos[last] if owner(n) == "JClaw"), key=lambda n: -histos[last][n][0])[:15]
    out += ["### JClaw types with the most live instances now", "",
            table(("class", "instances", "KB"),
                  [(n, histos[last][n][0], f"{histos[last][n][1] / 1024:.0f}") for n in busiest]), ""]
    now = sorted(trees[last].items(), key=lambda x: -x[1][0])
    out += [f"### The JVM and the {len(now) - 1} processes under it, by memory now", "",
            table(("pid", "name", "MB"), [(p, n, f"{v:.0f}") for p, (v, n) in now[:10]]), ""]
    if len(tags) == 1:
        return [*out, "No earlier snapshot of this process to compare with. A later audit compares with this one.", ""]

    # The middle one tells steady growth from a step; more columns would say no more.
    shown = [tags[0], *([tags[len(tags) // 2]] if len(tags) > 2 else []), last]
    days = (hours[last] - hours[tags[0]]) / 24
    snaps = {t: snapshot(paths[t]) for t in shown}
    for t in shown:
        snaps[t]["process_mb"] = trees[t][root][0] if root in trees[t] else None
        if snaps[t]["process_mb"] is not None and "committed_mb" in snaps[t]:
            snaps[t]["outside_mb"] = snaps[t]["process_mb"] - snaps[t]["committed_mb"]
        snaps[t]["children_mb"] = sum(v for p, (v, _) in trees[t].items() if p != root)
    fields = [f for f in FIELDS if not f[0].startswith("rss")]
    fields += [("process_mb", "process memory MB"), ("outside_mb", "process memory outside the heap MB"),
               ("children_mb", "memory of the processes under it MB")]
    rows = []
    for key, label in fields:
        values = [snaps[t].get(key) for t in shown]
        if None not in values:
            rows.append((label, *(f"{v:.0f}" for v in values), f"{(values[-1] - values[0]) / days:+.0f}"))
    out += [f"### Measures, over {days * 24:.1f} h", "", table(("measure", *shown, "per day"), rows), ""]

    steps = list(pairwise(shown))
    grew = [n for n in histos[last] if all(histos[b][n][0] > histos[a][n][0] for a, b in steps)]
    for who, limit in (("JClaw", 20), ("others", 15)):
        names = [n for n in grew if (owner(n) == "JClaw") == (who == "JClaw")]
        names.sort(key=lambda n: histos[shown[0]][n][1] - histos[last][n][1])
        out += [f"### Classes that grew between every two snapshots: {who}", "",
                table(("class", *shown, "instances per day", "Δ KB"),
                      [(n, *(histos[t][n][0] for t in shown),
                        f"{(histos[last][n][0] - histos[shown[0]][n][0]) / days:+.0f}",
                        f"{(histos[last][n][1] - histos[shown[0]][n][1]) / 1024:+.0f}") for n in names[:limit]])
                if names else "None.", ""]

    first = trees[shown[0]]
    moved = [(p, n, first[p][0], v) for p, (v, n) in trees[last].items()
             if p != root and p in first and v - first[p][0] >= 20]
    out += ["### Processes under it that grew by 20 MB or more", "",
            table(("pid", "name", "MB then", "MB now"),
                  [(p, n, f"{a:.0f}", f"{b:.0f}") for p, n, a, b in sorted(moved, key=lambda x: x[2] - x[3])])
            if moved else "None.", ""]
    return out + changed_entries(snaps, shown)


def main():
    kept = Path(sys.argv[1])
    tags = sorted(p.name for p in kept.iterdir() if p.is_dir())
    lines = ["# Slow leaks", ""]
    lines += gc_section(hours_up(str(kept / tags[-1] / "baseline")))
    lines += snapshots_section(kept, tags)
    print("\n".join(lines))


if __name__ == "__main__":
    main()
