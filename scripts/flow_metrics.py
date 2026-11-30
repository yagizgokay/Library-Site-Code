#!/usr/bin/env python3
"""Compute Kanban flow metrics from board history CSV files.

Reads every docs/kanban/history/*.csv (header:
item,from_column,to_column,timestamp_utc,member,note), replays the events in
chronological order and prints a Markdown report to stdout with:

  * per-item cycle time (In Progress -> Done) and lead time (Ready -> Done),
    as elapsed time and as active time (idle windows of the whole team removed)
  * throughput per day and per ISO week (items reaching Done)
  * items per merge (Done events that share a timestamp and mover)
  * WIP over time (change points, peak, time-weighted mean) and current WIP
  * age of unfinished items (now - In Progress entry)
  * currently blocked items
  * time spent per column per item, review wait and rework loops (bottleneck)
  * an optional before/after comparison at a policy change (--compare-at)
  * WIP-limit breaches (column limits and the per-person In Progress limit)

Definitions: docs/kanban/flow-metrics.md. Python 3 standard library only.

Usage:
  python3 scripts/flow_metrics.py [--history-dir DIR] [--now 2026-11-24T12:00:00Z]
                                  [--compare-at 2026-11-24T16:56:12Z] [--idle-gap-hours 2]
  python3 scripts/flow_metrics.py --check-merges [--ref main]
      compares history/merges-derived.csv with `git log --first-parent --merges <ref>`
      (every merge has a derived Done row with the merge's committer time in UTC, and every
      derived row names a merge); exit 1 on a mismatch.
"""
from __future__ import annotations

import argparse
import csv
import glob
import os
import re
import statistics
import subprocess
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone

COLUMNS = ["Backlog", "Ready", "In Progress", "Review", "Done"]
WIP_LIMITS = {"Ready": 4, "In Progress": 3, "Review": 2}
PER_PERSON_IN_PROGRESS = 1
WIP_COLUMNS = ("In Progress", "Review")
HEADER = ["item", "from_column", "to_column", "timestamp_utc", "member", "note"]

# Short or ASCII spellings used in early rows -> full member names.
MEMBER_ALIASES = {
    "emir": "Emir Furkan Oymak",
    "ismet": "İsmet Özkan",
    "i̇smet": "İsmet Özkan",
    "İsmet": "İsmet Özkan",
    "yagiz": "İbrahim Yağız Gökay",
    "yağız": "İbrahim Yağız Gökay",
    "Yağız": "İbrahim Yağız Gökay",
}
REVIEW_ACTIVITY = re.compile(r"\b(re-)?review (started|finished|completed)", re.IGNORECASE)
REVIEW_END = re.compile(r"finished|completed", re.IGNORECASE)
CHANGES_REQUESTED = re.compile(r"changes requested|request changes", re.IGNORECASE)


def normalise_member(name: str) -> str:
    name = name.strip()
    if name.startswith("coordinator"):
        return name
    return MEMBER_ALIASES.get(name, MEMBER_ALIASES.get(name.lower(), name))


@dataclass(frozen=True)
class Event:
    item: str
    from_column: str
    to_column: str
    ts: datetime
    member: str
    note: str
    source: str
    line: int

    @property
    def is_flag(self) -> bool:
        """An annotation row (BLOCKED, review started, ...) that does not move the card."""
        return self.from_column == self.to_column

    @property
    def derived(self) -> bool:
        return self.member.startswith("coordinator (derived")


def parse_ts(value: str) -> datetime:
    value = value.strip()
    if value.endswith("Z"):
        value = value[:-1] + "+00:00"
    ts = datetime.fromisoformat(value)
    if ts.tzinfo is None:
        raise ValueError(f"timestamp without timezone: {value!r}")
    return ts.astimezone(timezone.utc)


def load_events(history_dir: str) -> tuple[list[Event], list[str]]:
    events: list[Event] = []
    problems: list[str] = []
    seen: dict[tuple, str] = {}
    files = sorted(glob.glob(os.path.join(history_dir, "*.csv")))
    if not files:
        problems.append(f"no CSV files found in {history_dir}")
    for path in files:
        name = os.path.basename(path)
        with open(path, newline="", encoding="utf-8") as fh:
            reader = csv.DictReader(fh)
            if reader.fieldnames != HEADER:
                problems.append(f"{name}: unexpected header {reader.fieldnames}")
                continue
            for lineno, row in enumerate(reader, start=2):
                try:
                    frm, to = row["from_column"].strip(), row["to_column"].strip()
                    for col in (frm, to):
                        if col not in COLUMNS:
                            raise ValueError(f"unknown column {col!r}")
                    ev = Event(row["item"].strip(), frm, to, parse_ts(row["timestamp_utc"]),
                               normalise_member(row["member"]), (row["note"] or "").strip(),
                               name, lineno)
                except (ValueError, KeyError, AttributeError) as exc:
                    problems.append(f"{name}:{lineno}: skipped ({exc})")
                    continue
                key = (ev.item, ev.from_column, ev.to_column, ev.ts, ev.member, ev.note)
                if key in seen:
                    problems.append(f"{name}:{lineno}: exact duplicate of {seen[key]} ignored "
                                    f"({ev.item} {ev.from_column}→{ev.to_column} {fmt_ts(ev.ts)}; "
                                    "typically a `merge=union` artefact)")
                    continue
                seen[key] = f"{name}:{lineno}"
                events.append(ev)
    events.sort(key=lambda e: (e.ts, e.source, e.line))
    return events, problems


def fmt_ts(ts: datetime | None) -> str:
    return ts.strftime("%Y-%m-%d %H:%M") if ts else "—"


def hours(delta: timedelta | None) -> float | None:
    return None if delta is None else delta.total_seconds() / 3600


def fmt_dur(delta: timedelta | None) -> str:
    if delta is None:
        return "n/a"
    h = hours(delta)
    if h < 1:
        return f"{h * 60:.0f} min"
    return f"{h:.1f} h"


def fmt_h(value: float | None) -> str:
    return "n/a" if value is None else fmt_dur(timedelta(hours=value))


def iso_week(ts: datetime) -> str:
    year, week, _ = ts.isocalendar()
    return f"{year}-W{week:02d}"


def sort_key(item: str) -> tuple:
    """LIB-2 < LIB-10 < LIB-32 < LIB-32a < LIB-32b; anything else last."""
    m = re.fullmatch(r"([A-Za-z]+)-(\d+)([a-z]*)", item)
    return (m.group(1), int(m.group(2)), m.group(3)) if m else ("~", sys.maxsize, item)


def percentile(values: list[float], p: float) -> float:
    """Nearest-rank percentile."""
    s = sorted(values)
    rank = -(-p * len(s) // 100)  # ceil
    return s[max(0, min(len(s) - 1, int(rank) - 1))]


class IdleWindows:
    """Gaps between consecutive board events longer than a threshold (nobody moved anything)."""

    def __init__(self, events: list[Event], gap: timedelta):
        stamps = sorted({e.ts for e in events})
        self.windows = [(a, b) for a, b in zip(stamps, stamps[1:]) if b - a > gap]

    def active(self, start: datetime, end: datetime) -> timedelta:
        total = end - start
        for a, b in self.windows:
            lo, hi = max(a, start), min(b, end)
            if hi > lo:
                total -= hi - lo
        return total


def stats_line(label: str, values: list[float]) -> str:
    if not values:
        return f"| {label} | 0 | n/a | n/a | n/a | n/a | n/a |"
    p85 = fmt_h(percentile(values, 85)) if len(values) >= 10 else "(n < 10)"
    return (f"| {label} | {len(values)} | {fmt_h(statistics.median(values))} | "
            f"{fmt_h(statistics.mean(values))} | {p85} | {fmt_h(min(values))} | {fmt_h(max(values))} |")


def git_sha(root: str) -> str:
    try:
        out = subprocess.run(["git", "rev-parse", "--short", "HEAD"], cwd=root,
                             capture_output=True, text=True, check=True)
        sha = out.stdout.strip()
        # The report must say when it was computed from rows that are not committed yet.
        dirty = subprocess.run(["git", "status", "--porcelain", "--", "docs/kanban/history"], cwd=root,
                               capture_output=True, text=True, check=True).stdout.split("\n")
        changed = sorted({os.path.basename(line[3:]) for line in dirty if line.strip()})
        if changed:
            return f"{sha}` + uncommitted rows in `{', '.join(changed)}"
        return sha
    except (OSError, subprocess.CalledProcessError):
        return "unknown"


def build_report(events: list[Event], problems: list[str], now: datetime,
                 compare_at: datetime | None = None, idle_gap: timedelta = timedelta(hours=2),
                 sha: str = "unknown") -> str:
    idle = IdleWindows(events, idle_gap)
    first_entry: dict[str, dict[str, datetime]] = defaultdict(dict)
    current: dict[str, str] = {}
    entered_at: dict[str, datetime] = {}
    col_active: dict[str, Counter] = defaultdict(Counter)  # item -> column -> active hours
    blocked: dict[str, Event] = {}
    owner: dict[str, str] = {}
    expedite: set[str] = set()
    rework: Counter = Counter()
    verdicts_cr: Counter = Counter()
    reopened: list[Event] = []
    first_review_activity: dict[str, datetime] = {}
    review_rows: dict[str, list[tuple[datetime, str, str]]] = defaultdict(list)
    done_events: list[Event] = []
    breaches: list[dict] = []
    person_breaches: list[dict] = []
    open_ep: dict[str, dict | None] = defaultdict(lambda: None)
    last_approval: dict[str, datetime] = {}
    approval_to_merge: dict[str, float] = {}

    def track(store: list[dict], key: str, is_over: bool, n: int, limit: int, items: list[str],
              ev: Event) -> None:
        """Breach episodes: start, end, peak count and the items at the peak."""
        ep = open_ep[key]
        if is_over and ep is None:
            ep = {"key": key, "start": ev.ts, "end": None, "limit": limit, "peak": n,
                  "peak_items": items, "trigger": f"{ev.item} by {ev.member}"}
            store.append(ep)
            open_ep[key] = ep
        elif is_over and n > ep["peak"]:
            ep["peak"], ep["peak_items"] = n, items
        elif not is_over and ep is not None:
            ep["end"] = ev.ts
            open_ep[key] = None
    timeline: list[tuple[datetime, int, int, int, str]] = []
    # (timestamp, kind, Review already at/over its limit): kind "pull" = Ready -> In Progress,
    # "to_review" = any move into Review. Measures whether "stop starting" was followed.
    starts: list[tuple[datetime, str, bool, str]] = []
    # Review visits per item as (enter, leave) - used to split time in Review at --compare-at.
    review_visits: dict[str, list[tuple[datetime, datetime]]] = defaultdict(list)
    derived_count = 0

    def close_interval(item: str, ts: datetime) -> None:
        col = current.get(item)
        if col is not None and item in entered_at:
            col_active[item][col] += hours(idle.active(entered_at[item], ts))
            if col == "Review":
                review_visits[item].append((entered_at[item], ts))

    for ev in events:
        if ev.derived:
            derived_count += 1
        if ev.note.lower().startswith("expedite"):
            expedite.add(ev.item)
        if ev.is_flag:
            if ev.note.upper().startswith("BLOCKED"):
                blocked[ev.item] = ev
            elif ev.note.upper().startswith("UNBLOCKED"):
                blocked.pop(ev.item, None)
            if REVIEW_ACTIVITY.search(ev.note):
                first_review_activity.setdefault(ev.item, ev.ts)
                if REVIEW_END.search(ev.note):
                    cr = bool(CHANGES_REQUESTED.search(ev.note))
                    review_rows[ev.item].append((ev.ts, ev.member, "changes requested" if cr else "approved"))
                    if cr:
                        verdicts_cr[ev.item] += 1
                    else:
                        last_approval[ev.item] = ev.ts
            continue
        review_full = Counter(current.values()).get("Review", 0) >= WIP_LIMITS["Review"]
        if ev.from_column in ("Backlog", "Ready") and ev.to_column == "In Progress":
            starts.append((ev.ts, "pull", review_full, ev.member))
        if ev.to_column == "Review":
            starts.append((ev.ts, "to_review", review_full, ev.member))
        prev = current.get(ev.item)
        if prev == "Done" and ev.from_column != "Done":
            reopened.append(ev)
        elif prev is not None and prev != ev.from_column:
            problems.append(f"{ev.source}:{ev.line}: {ev.item} moved from {ev.from_column} "
                            f"but was in {prev}")
        if ev.from_column == "Review" and ev.to_column == "In Progress":
            rework[ev.item] += 1
        if ev.from_column in ("Backlog", "Ready") and ev.to_column == "In Progress":
            owner.setdefault(ev.item, ev.member)
        close_interval(ev.item, ev.ts)
        current[ev.item] = ev.to_column
        entered_at[ev.item] = ev.ts
        first_entry[ev.item].setdefault(ev.to_column, ev.ts)
        if ev.to_column == "Done":
            blocked.pop(ev.item, None)
            done_events.append(ev)
            if ev.item in last_approval and ev.item not in approval_to_merge:
                approval_to_merge[ev.item] = hours(idle.active(last_approval[ev.item], ev.ts))

        counts = Counter(current.values())
        timeline.append((ev.ts, counts.get("Ready", 0), counts.get("In Progress", 0),
                         counts.get("Review", 0), f"{ev.item} {ev.from_column}→{ev.to_column}"))
        exp_in_ip = any(current.get(i) == "In Progress" for i in expedite)
        for col, limit in WIP_LIMITS.items():
            eff = limit + 1 if col == "In Progress" and exp_in_ip else limit
            n = counts.get(col, 0)
            items = sorted((i for i, c in current.items() if c == col), key=sort_key)
            track(breaches, col, n > eff, n, eff, items, ev)
        per_person = Counter(owner.get(i, "?") for i, c in current.items() if c == "In Progress")
        for person in set(per_person) | {k for k, v in open_ep.items() if v and k in owner.values()}:
            n = per_person.get(person, 0)
            items = sorted((i for i, c in current.items()
                            if c == "In Progress" and owner.get(i) == person), key=sort_key)
            track(person_breaches, person, n > PER_PERSON_IN_PROGRESS, n, PER_PERSON_IN_PROGRESS, items, ev)

    for item in list(current):
        if current[item] != "Done":
            close_interval(item, now)

    out: list[str] = []
    out.append("# Flow Metrics Report")
    out.append("")
    out.append(f"Generated by `scripts/flow_metrics.py` at "
               f"{datetime.now(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')} on commit `{sha}`; "
               f"now = {now.strftime('%Y-%m-%dT%H:%M:%SZ')}; {len(events)} events, of which "
               f"{derived_count} are Done rows derived from merge commits "
               "(`docs/kanban/history/merges-derived.csv`). Definitions: `docs/kanban/flow-metrics.md`.")
    out.append("")
    if events:
        out.append(f"**Time scale.** The board history covers {fmt_ts(events[0].ts)} → "
                   f"{fmt_ts(events[-1].ts)} UTC of real time.")
        if idle.windows:
            out.append(f"Idle windows (no board event for more than {hours(idle_gap):.0f} h): "
                       + "; ".join(f"{fmt_ts(a)} → {fmt_ts(b)}" for a, b in idle.windows)
                       + ". *Elapsed* times include them; *active* times remove them.")
        out.append("The time scale is compressed: the project ran in real time on two days, so the numbers "
                   "compare items with each other and before/after a policy change; they are not "
                   "comparable with the 2-working-day item-size policy.")
        out.append("")

    # --- 1. cycle and lead time ----------------------------------------------
    out.append("## 1. Cycle time and lead time per item")
    out.append("")
    out.append("| Item | Class | Ready | In Progress | Done (first) | Cycle elapsed | Cycle active | "
               "Lead elapsed | Lead active |")
    out.append("|---|---|---|---|---|---|---|---|---|")
    cyc_el, cyc_ac, lead_el, lead_ac = [], [], [], []
    for item in sorted(first_entry, key=sort_key):
        fe = first_entry[item]
        done, ip, ready = fe.get("Done"), fe.get("In Progress"), fe.get("Ready")
        cycle = done - ip if done and ip else None
        cycle_a = idle.active(ip, done) if cycle is not None else None
        lead = done - ready if done and ready else None
        lead_a = idle.active(ready, done) if lead is not None else None
        if cycle is not None:
            cyc_el.append(hours(cycle))
            cyc_ac.append(hours(cycle_a))
        if lead is not None:
            lead_el.append(hours(lead))
            lead_ac.append(hours(lead_a))
        klass = "Expedite" if item in expedite else "Standard"
        out.append(f"| {item} | {klass} | {fmt_ts(ready)} | {fmt_ts(ip)} | {fmt_ts(done)} | "
                   f"{fmt_dur(cycle)} | {fmt_dur(cycle_a)} | {fmt_dur(lead)} | {fmt_dur(lead_a)} |")
    out.append("")
    out.append("| Statistic | n | Median | Mean | 85th pct | Min | Max |")
    out.append("|---|---|---|---|---|---|---|")
    out.append(stats_line("Cycle time, elapsed", cyc_el))
    out.append(stats_line("Cycle time, active", cyc_ac))
    out.append(stats_line("Lead time, elapsed", lead_el))
    out.append(stats_line("Lead time, active", lead_ac))
    out.append("")
    no_ready = sorted((i for i, fe in first_entry.items() if "Done" in fe and "Ready" not in fe), key=sort_key)
    no_ip = sorted((i for i, fe in first_entry.items() if "Done" in fe and "In Progress" not in fe), key=sort_key)
    if no_ip:
        out.append("Done without a recorded In Progress entry (cycle time n/a): " + ", ".join(no_ip) + ".")
    if no_ready:
        out.append("Done without a recorded Ready entry (lead time n/a; the `Backlog/Ready → In Progress` "
                   "row was written as `Ready → In Progress` without an earlier `→ Ready` row): "
                   + ", ".join(no_ready) + ".")
    out.append("")

    # --- 2. throughput ---------------------------------------------------------
    out.append("## 2. Throughput")
    out.append("")
    daily = Counter(fe["Done"].strftime("%Y-%m-%d") for fe in first_entry.values() if "Done" in fe)
    weekly = Counter(iso_week(fe["Done"]) for fe in first_entry.values() if "Done" in fe)
    if daily:
        out.append("| Day (UTC) | Items reaching Done |")
        out.append("|---|---|")
        for day in sorted(daily):
            out.append(f"| {day} | {daily[day]} |")
        out.append("")
        out.append("| ISO week | Items reaching Done |")
        out.append("|---|---|")
        for week in sorted(weekly):
            out.append(f"| {week} | {weekly[week]} |")
    else:
        out.append("No item has reached Done yet.")
    out.append("")
    batches: dict[tuple, list[str]] = defaultdict(list)
    for ev in done_events:
        batches[(ev.ts, ev.member)].append(ev.item)
    if batches:
        sizes = [len(v) for v in batches.values()]
        n_merge = sum(1 for _, m in batches if m.startswith("coordinator (derived"))
        out.append(f"Items per merge (Done events sharing timestamp and mover): {len(batches)} Done batches "
                   f"({n_merge} merge commits on `main`, {len(batches) - n_merge} recorded directly), "
                   f"sizes {sorted(sizes, reverse=True)}, mean {statistics.mean(sizes):.2f}.")
        out.append("")
        out.append("| Done at (UTC) | Merged by | Items |")
        out.append("|---|---|---|")
        for (ts, member), items in sorted(batches.items()):
            out.append(f"| {fmt_ts(ts)} | {member} | {', '.join(items)} |")
        out.append("")

    # --- 3. WIP over time ------------------------------------------------------
    out.append("## 3. WIP over time")
    out.append("")
    out.append("Change points only (a row is printed when a column count changes). WIP = In Progress + "
               "Review. ⚠ = Review or In Progress over its column limit.")
    out.append("")
    out.append("| When (UTC) | Ready | In Progress | Review | WIP | Move |")
    out.append("|---|---|---|---|---|---|")
    last = None
    for ts, r, ip, rv, move in timeline:
        if (r, ip, rv) != last:
            flag = " ⚠" if rv > WIP_LIMITS["Review"] or ip > WIP_LIMITS["In Progress"] else ""
            out.append(f"| {fmt_ts(ts)} | {r} | {ip} | {rv}{flag} | {ip + rv} | {move} |")
            last = (r, ip, rv)
    out.append("")
    if timeline:
        occ: dict[str, float] = defaultdict(float)
        above: dict[str, float] = defaultdict(float)
        peak: dict[str, int] = defaultdict(int)
        total = 0.0
        ends = [t[0] for t in timeline[1:]] + [max(now, timeline[-1][0])]
        for (ts, r, ip, rv, _), end in zip(timeline, ends):
            span = hours(idle.active(ts, end))
            total += span
            for col, n in (("Ready", r), ("In Progress", ip), ("Review", rv)):
                occ[col] += n * span
                peak[col] = max(peak[col], n)
                if n > WIP_LIMITS[col]:
                    above[col] += span
        out.append("| Column | Peak | Time-weighted mean (active time) | Active time over limit |")
        out.append("|---|---|---|---|")
        for col in ("Ready", "In Progress", "Review"):
            mean = occ[col] / total if total else 0.0
            share = f"{fmt_h(above[col])} ({100 * above[col] / total:.0f} %)" if total else "n/a"
            out.append(f"| {col} | {peak[col]} | {mean:.2f} | {share} |")
        out.append("")
        out.append(f"Active time from the first event to now: {fmt_h(total)}.")
        out.append("")

    # --- 4. current WIP --------------------------------------------------------
    out.append("## 4. Current WIP per column")
    out.append("")
    counts = Counter(current.values())
    out.append("| Column | Items | Limit | Status |")
    out.append("|---|---|---|---|")
    for col in COLUMNS:
        limit = WIP_LIMITS.get(col)
        n = counts.get(col, 0)
        status = "—" if limit is None else ("**BREACH**" if n > limit else "ok")
        out.append(f"| {col} | {n} | {limit if limit is not None else '∞'} | {status} |")
    out.append("")
    out.append(f"WIP (In Progress + Review) now: **{sum(counts.get(c, 0) for c in WIP_COLUMNS)}**.")
    out.append("")

    # --- 5. age ----------------------------------------------------------------
    out.append("## 5. Work item age (unfinished items)")
    out.append("")
    aging = [(i, c) for i, c in current.items() if c in WIP_COLUMNS]
    if aging:
        out.append("| Item | Column | In Progress since | Age elapsed | Age active | Blocked |")
        out.append("|---|---|---|---|---|---|")
        for item, col in sorted(aging, key=lambda x: first_entry[x[0]].get("In Progress", now)):
            ip = first_entry[item].get("In Progress")
            age = now - ip if ip else None
            age_a = idle.active(ip, now) if ip else None
            flag = f"BLOCKED since {fmt_ts(blocked[item].ts)}" if item in blocked else ""
            out.append(f"| {item} | {col} | {fmt_ts(ip)} | {fmt_dur(age)} | {fmt_dur(age_a)} | {flag} |")
    else:
        out.append("No item is currently in In Progress or Review.")
    waiting = sorted((i for i, c in current.items() if c in ("Backlog", "Ready")), key=sort_key)
    if waiting:
        out.append("")
        out.append("Not started (Backlog/Ready): " + ", ".join(f"{i} ({current[i]})" for i in waiting) + ".")
    out.append("")

    out.append("## 6. Blocked items")
    out.append("")
    if blocked:
        for item, ev in sorted(blocked.items()):
            out.append(f"- {item} ({current.get(item, '?')}): {ev.note} (since {fmt_ts(ev.ts)})")
    else:
        out.append("None.")
    out.append("")

    # --- 7. bottleneck ---------------------------------------------------------
    out.append("## 7. Bottleneck analysis: time per column, review wait, rework loops")
    out.append("")
    out.append("Active time per column (idle windows removed; all visits summed); *review wait* = first "
               "entry into Review → first review-activity row (`review started` / `finished` / "
               "`completed`); *rework* = `Review → In Progress` moves; *CR verdicts* = review-finished rows "
               "with “changes requested” / “request changes”.")
    out.append("")
    out.append("| Item | In Progress (active) | Review (active) | Review share | Review wait (active) | "
               "Rework loops | CR verdicts | Reviewers (verdict rows) |")
    out.append("|---|---|---|---|---|---|---|---|")
    ip_vals, rv_vals, wait_vals, shares = [], [], [], []
    per_item_wait: dict[str, float] = {}
    per_item_review: dict[str, float] = {}
    for item in sorted(first_entry, key=sort_key):
        if "In Progress" not in first_entry[item]:
            continue
        ip_a = col_active[item]["In Progress"]
        rv_a = col_active[item]["Review"]
        share = rv_a / (ip_a + rv_a) if (ip_a + rv_a) > 0 else None
        rv_entry = first_entry[item].get("Review")
        first_rev = first_review_activity.get(item)
        wait = None
        if rv_entry and first_rev and first_rev >= rv_entry:
            wait = hours(idle.active(rv_entry, first_rev))
            wait_vals.append(wait)
            per_item_wait[item] = wait
        finished = "Done" in first_entry[item]
        if finished:
            ip_vals.append(ip_a)
            if rv_entry:
                rv_vals.append(rv_a)
                per_item_review[item] = rv_a
            if share is not None:
                shares.append(share)
        names = ", ".join(sorted({m for _, m, _ in review_rows[item]})) or "—"
        out.append(f"| {item} | {fmt_h(ip_a)} | {fmt_h(rv_a)} | "
                   f"{'n/a' if share is None else f'{100 * share:.0f} %'} | {fmt_h(wait)} | "
                   f"{rework[item]} | {verdicts_cr[item]} | {names} |")
    out.append("")
    out.append("| Statistic (finished items) | n | Median | Mean | 85th pct | Min | Max |")
    out.append("|---|---|---|---|---|---|---|")
    out.append(stats_line("Time in In Progress (active)", ip_vals))
    out.append(stats_line("Time in Review (active)", rv_vals))
    out.append(stats_line("Review wait (active, all items)", wait_vals))
    out.append(stats_line("Last approval → Done (merge wait, active)", list(approval_to_merge.values())))
    out.append("")
    if approval_to_merge:
        out.append("Merge wait per item: " + ", ".join(
            f"{i} {fmt_h(v)}" for i, v in sorted(approval_to_merge.items(), key=lambda x: sort_key(x[0]))) + ".")
        out.append("")
    if shares:
        out.append(f"Median share of (In Progress + Review) active time spent in Review: "
                   f"**{100 * statistics.median(shares):.0f} %** over {len(shares)} finished items; "
                   f"{sum(1 for s in shares if s > 0.5)} of {len(shares)} spent more active time in Review "
                   "than in In Progress.")
        out.append("")
    pulls = [f for _, k, f, _ in starts if k == "pull"]
    to_rv = [f for _, k, f, _ in starts if k == "to_review"]
    out.append(f"Stop-starting check: **{sum(pulls)} of {len(pulls)}** pulls (Backlog/Ready → In Progress) and "
               f"**{sum(to_rv)} of {len(to_rv)}** moves into Review happened while Review was already at or "
               f"over its limit ({WIP_LIMITS['Review']}).")
    out.append("")
    out.append(f"Rework loops (Review → In Progress): **{sum(rework.values())}** on {len(rework)} items "
               f"({', '.join(f'{i}×{n}' for i, n in sorted(rework.items(), key=lambda x: sort_key(x[0])))}). "
               f"Review verdict rows “changes requested”: **{sum(verdicts_cr.values())}** on "
               f"{len(verdicts_cr)} items.")
    out.append("")
    if reopened:
        out.append("Reopened after Done: " + "; ".join(
            f"{e.item} at {fmt_ts(e.ts)} ({e.from_column}→{e.to_column}, {e.source}:{e.line})" for e in reopened)
            + ". The row's `from_column` is not Done because no Done row existed when it was written.")
        out.append("")
    rev_count = Counter(m for lst in review_rows.values() for _, m, _ in lst)
    if rev_count:
        out.append("Review verdict rows per reviewer: "
                   + ", ".join(f"{m} {n}" for m, n in rev_count.most_common()) + ".")
        out.append("")

    # --- 8. before / after -----------------------------------------------------
    if compare_at is not None:
        out.append(f"## 8. Before / after {compare_at.strftime('%Y-%m-%dT%H:%M:%SZ')}")
        out.append("")
        cut = compare_at

        def split(intervals: list[tuple[datetime, datetime]]) -> tuple[float, float]:
            """Active hours of the intervals that fall before / at-or-after the cut."""
            b = a = 0.0
            for lo, hi in intervals:
                if lo < cut:
                    b += hours(idle.active(lo, min(hi, cut)))
                if hi > cut:
                    a += hours(idle.active(max(lo, cut), hi))
            return b, a

        wait_split = {i: split([(first_entry[i]["Review"], first_review_activity[i])]) for i in per_item_wait}
        review_split = {i: split(review_visits[i]) for i in per_item_review}
        straddle_wait = sorted((i for i, (b, a) in wait_split.items() if b > 0 and a > 0), key=sort_key)
        straddle_review = sorted((i for i, (b, a) in review_split.items() if b > 0 and a > 0), key=sort_key)
        out.append("Each item is assigned to the period in which **most of its active time for that measure** "
                   "happened (before / at-or-after the instant). Items whose time spans the instant "
                   "(*straddlers*) are listed below the table, and a second row excludes them.")
        out.append("")
        out.append("| Measure | Before: n / median / max | After: n / median / max |")
        out.append("|---|---|---|")

        def group(values: dict[str, float], parts: dict[str, tuple[float, float]],
                  exclude: list[str] = ()) -> list[str]:
            res = []
            for before in (True, False):
                vals = [v for i, v in values.items()
                        if i not in exclude and (parts[i][0] > parts[i][1]) == before]
                res.append(f"{len(vals)} / {fmt_h(statistics.median(vals))} / {fmt_h(max(vals))}"
                           if vals else "0 / n/a / n/a")
            return res

        b, a = group(per_item_wait, wait_split)
        out.append(f"| Review wait (active), by majority of the wait | {b} | {a} |")
        b, a = group(per_item_wait, wait_split, straddle_wait)
        out.append(f"| Review wait (active), straddlers excluded | {b} | {a} |")
        b, a = group(per_item_review, review_split)
        out.append(f"| Time in Review (active), finished items, by majority | {b} | {a} |")
        b, a = group(per_item_review, review_split, straddle_review)
        out.append(f"| Time in Review (active), finished items, straddlers excluded | {b} | {a} |")
        peaks = []
        for before in (True, False):
            vals = [rv for ts, _, _, rv, _ in timeline if (ts < compare_at) == before]
            peaks.append(str(max(vals)) if vals else "n/a")
        out.append(f"| Peak Review column count | {peaks[0]} | {peaks[1]} |")
        for kind, label in (("pull", "Pulls into In Progress while Review ≥ limit"),
                            ("to_review", "Moves into Review while Review ≥ limit")):
            cells = []
            for before in (True, False):
                flags = [f for ts, k, f, _ in starts if k == kind and (ts < compare_at) == before]
                cells.append(f"{sum(flags)} of {len(flags)}")
            out.append(f"| {label} | {cells[0]} | {cells[1]} |")
        cells = []
        for before in (True, False):
            by = Counter(m for ts, k, f, m in starts if k == "pull" and f and (ts < compare_at) == before)
            cells.append(", ".join(f"{m} {n}" for m, n in by.most_common()) or "—")
        out.append(f"| Pulls while Review ≥ limit, by member | {cells[0]} | {cells[1]} |")
        rv_b = Counter(m for lst in review_rows.values() for ts, m, _ in lst if ts < compare_at)
        rv_a = Counter(m for lst in review_rows.values() for ts, m, _ in lst if ts >= compare_at)
        out.append(f"| Review verdict rows per reviewer | "
                   f"{', '.join(f'{m} {n}' for m, n in rv_b.most_common()) or '—'} | "
                   f"{', '.join(f'{m} {n}' for m, n in rv_a.most_common()) or '—'} |")
        out.append("")
        for label, names, parts in (("Review wait", straddle_wait, wait_split),
                                    ("Time in Review", straddle_review, review_split)):
            out.append(f"Straddlers, {label} (active before / after): " + (", ".join(
                f"{i} {fmt_h(parts[i][0])} / {fmt_h(parts[i][1])}" for i in names) or "none") + ".")
            out.append("")

    # --- 9. breaches -----------------------------------------------------------
    out.append("## 9. WIP-limit breaches (detected by replay)")
    out.append("")
    out.append(f"Column limits: {', '.join(f'{c} {n}' for c, n in WIP_LIMITS.items())} (In Progress +1 while "
               "an Expedite item is in it). One row per episode: from the move that takes the column over "
               "its limit to the move that brings it back.")
    out.append("")
    def episodes(store: list[dict], label: str) -> None:
        out.append(f"| Start (UTC) | End (UTC) | {label} | Peak / limit | Items at peak | Triggering move | "
                   "Active duration |")
        out.append("|---|---|---|---|---|---|---|")
        for ep in store:
            end = ep["end"] or now
            out.append(f"| {fmt_ts(ep['start'])} | {fmt_ts(ep['end']) if ep['end'] else 'open'} | {ep['key']} | "
                       f"{ep['peak']} / {ep['limit']} | {', '.join(ep['peak_items'])} | {ep['trigger']} | "
                       f"{fmt_dur(idle.active(ep['start'], end))} |")

    if breaches:
        episodes(breaches, "Column")
    else:
        out.append("No column breach detected.")
    out.append("")
    out.append(f"Per-person In Progress limit {PER_PERSON_IN_PROGRESS} (owner = member who moved the item "
               "Backlog/Ready → In Progress):")
    out.append("")
    if person_breaches:
        episodes(person_breaches, "Owner")
    else:
        out.append("No per-person breach detected.")
    out.append("")

    if problems:
        out.append("## 10. Data problems")
        out.append("")
        out.extend(f"- {p}" for p in problems)
        out.append("")
    return "\n".join(out)


DERIVED_SHA = re.compile(r"derived from merge commit ([0-9a-f]{7,40})")


def check_merges(root: str, history_dir: str, ref: str) -> int:
    """Compare merges-derived.csv with the first-parent merge commits on `ref`."""
    log = subprocess.run(["git", "log", "--first-parent", "--merges", ref, "--format=%h|%cI|%s"],
                         cwd=root, capture_output=True, text=True, check=True).stdout
    merges = {}
    for line in log.splitlines():
        sha, iso, subject = line.split("|", 2)
        merges[sha] = (parse_ts(iso), subject)
    rows = []
    with open(os.path.join(history_dir, "merges-derived.csv"), newline="", encoding="utf-8") as fh:
        for lineno, row in enumerate(csv.DictReader(fh), start=2):
            m = DERIVED_SHA.search(row["member"])
            rows.append((lineno, row["item"], parse_ts(row["timestamp_utc"]), m.group(1) if m else None))
    errors, notes = [], []
    covered = set()
    for lineno, item, ts, sha in rows:
        hit = next((k for k in merges if sha and (k.startswith(sha) or sha.startswith(k))), None)
        if hit is None:
            errors.append(f"merges-derived.csv:{lineno}: {item} names {sha}, not a first-parent merge on {ref}")
            continue
        covered.add(hit)
        if ts != merges[hit][0]:
            errors.append(f"merges-derived.csv:{lineno}: {item} at {fmt_ts(ts)} but merge {hit} "
                          f"is at {fmt_ts(merges[hit][0])}")
        subject = merges[hit][1]
        keys = set(re.findall(r"LIB-\d+[a-z]?", subject))
        for lo, hi in re.findall(r"LIB-(\d+)\.\.LIB-(\d+)", subject):  # ranges such as LIB-10..LIB-13
            keys |= {f"LIB-{n}" for n in range(int(lo), int(hi) + 1)}
        if item not in keys:
            notes.append(f"merges-derived.csv:{lineno}: {item} not in the subject of {hit} (see the row note)")
    for sha in merges:
        if sha not in covered:
            errors.append(f"merge {sha} ({merges[sha][1]}) has no derived Done row")
    print(f"{len(merges)} first-parent merges on {ref}, {len(rows)} derived rows: "
          f"{len(errors)} mismatch(es), {len(notes)} note(s)")
    for line in errors + notes:
        print("  " + line)
    return 1 if errors else 0


def main(argv: list[str] | None = None) -> int:
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--history-dir", default=os.path.join(root, "docs", "kanban", "history"))
    parser.add_argument("--now", help="ISO-8601 UTC instant used for item age (default: current time)")
    parser.add_argument("--compare-at", help="ISO-8601 UTC instant of a policy change for a before/after table")
    parser.add_argument("--idle-gap-hours", type=float, default=2.0,
                        help="gap between board events treated as idle time (default 2)")
    parser.add_argument("--check-merges", action="store_true",
                        help="compare history/merges-derived.csv with git log and exit")
    parser.add_argument("--ref", default="main", help="branch for --check-merges (default main)")
    args = parser.parse_args(argv)
    if args.check_merges:
        return check_merges(root, args.history_dir, args.ref)
    now = parse_ts(args.now) if args.now else datetime.now(timezone.utc)
    compare_at = parse_ts(args.compare_at) if args.compare_at else None
    events, problems = load_events(args.history_dir)
    if args.now:
        # A snapshot: rows written after --now are left out, so an older report can be reproduced.
        later = [e for e in events if e.ts > now]
        if later:
            events = [e for e in events if e.ts <= now]
            problems.append(f"{len(later)} row(s) after --now {now.strftime('%Y-%m-%dT%H:%M:%SZ')} "
                            "left out (snapshot)")
    print(build_report(events, problems, now, compare_at, timedelta(hours=args.idle_gap_hours),
                       git_sha(root)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
