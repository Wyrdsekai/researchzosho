#!/usr/bin/env python3
"""Where a research run's time went, and what its steps waited for, from its trace (catalog/traces/<job>.jsonl).

    python3 -I scripts/run-shape.py TRACE.jsonl                       # the run's shape
    python3 -I scripts/run-shape.py TRACE.jsonl --servers SERVERS.json # and the same run on other model servers
    python3 -I scripts/run-shape.py --check                           # the script's own worked cases

It prints numbers, lane names, seats and tool names; never the text of a message, a page or a query.

What it reads. Every line of a trace written since 2026-12-01 has an id and a lane; a step (a model call, a tool action) has the time
it began and its milliseconds. A step needs the step before it in its lane, unless it is marked free, and every id in its `after`.
A line inside another step (a page check inside a fetch, a decline check inside the call whose reply it reads) is listed in that step's
`inner`: its time is within the step's, and it is not a step of its own here.

What it prints.
  - by stage: when it began and ended (minutes from the run's start), its time inside model calls, inside tools, and inside
    neither (the stage's span when none of its steps was running: waits for a turn's place, the program's own work);
  - the prompt tokens read afresh and from the server's cache, by stage and by lane, where the server said its cache;
    and for each lane how many of its turns kept the whole earlier prompt at the front (the rule: a turn whose cached tokens are at
    least 95 % of the prompt tokens of the turn before it in its lane; servers cache in blocks, so a little short of all still
    counts; a turn whose server did not say is not judged);
  - the lanes, each with its steps and its time;
  - the library's own questions inside the steps (the page check, the guard model's screen, the decline check), by seat and by
    the server of its own a line names (drive: page-check, page-guard), with their time, their tokens and, for the guard, how many
    pages it let through and how many it asked on;
  - as it ran: the run's length, from its first step's start to its last step's end;
  - what the needs allow: the longest chain of steps that each needed the one before, every lane and every free step beside the
    others, as many at once as there are;
  - the same with at most 1, 2 and 8 at once, of every kind of step and of model calls alone (the tools then run beside freely).
    The rule: a step starts as soon as every step it needs has ended and a place is free; among the steps ready at one moment, the
    one the trace wrote first goes first. With at most 1 it is the sum of every step's time;
  - the steps on the longest chain, by lane.
These lengths are the steps' own time only: the program's work between steps and a step's wait for its turn's place are in no step,
so the length as it ran also holds them, and these do not.

The servers what-if (--servers FILE). The file is a JSON list of servers (or {"servers": [...]}), each:
    {"name": "card", "at_once": 2, "read_per_s": 1300, "write_per_s": 35, "shared": true, "seats": ["workers", "write-up"]}
at_once: how many calls it runs at once (more wait in line). read_per_s, write_per_s: prompt tokens read a second and tokens written a
second. shared: true when those speeds are the server's total, split evenly between the calls it runs at once (a local card); false
when each call gets the full speed (a hosted model). seats: which calls it takes, by any of a call's seat, stage, drive (workers,
judge) or lane kind (worker, check, page…), or "*" for any; the first server in the file that takes a call runs it.
A call's time on its server is its fresh prompt tokens over the read speed plus its completion tokens over the write speed; a call
whose server did not say its cache counts its whole prompt as fresh, and a call with no token counts takes its recorded time as its
work at full speed (and its place; on a shared server it shares the speed as the others do). Tools keep their recorded times and run
beside everything. The steps are scheduled by the recorded needs. It cannot know
what another model would have written: the same tokens, the same steps, the same turns are assumed.

An example file, from figures measured on this project's machines (one local card alone reads about 1,300 prompt tokens a second
and writes about 35; with two calls at once it writes about 16 each, so its speed is shared; a hosted model answered a worker turn of
23,000 prompt tokens in about 2.4 seconds; that model's writing speed was not measured, put your own):
    [{"name": "card", "at_once": 2, "read_per_s": 1300, "write_per_s": 35, "shared": true, "seats": ["*"]}]
    [{"name": "card", "at_once": 2, "read_per_s": 1300, "write_per_s": 35, "shared": true, "seats": ["workers", "write-up"]},
     {"name": "hosted", "at_once": 8, "read_per_s": 9600, "write_per_s": 60, "shared": false, "seats": ["*"]}]

A trace written before 2026-12-01 has no ids, lanes or tool lines: the script says what it can tell from it (the calls by seat, their
time, the tokens) and what it cannot.

Standard library only. Exit codes: 0 done; 1 --check found a wrong number; 2 nothing to read.
"""
from __future__ import annotations

import argparse
import heapq
import json
import re
import sys
from collections import defaultdict
from datetime import datetime, timezone

KEPT_SHARE = 0.95   # a turn kept the earlier prompt at the front when its cached tokens are at least this share of the turn before's prompt


# ---- reading ----

def read(path: str) -> list[dict]:
    out = []
    with open(path, encoding="utf-8") as f:
        for raw in f:
            raw = raw.strip()
            if not raw:
                continue
            try:
                j = json.loads(raw)
            except ValueError:
                continue
            if isinstance(j, dict):
                out.append(j)
    return out


_ISO = re.compile(r"^(\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d):(\d\d)(?:\.(\d+))?Z$")


def iso_ms(v) -> float | None:
    """An instant as the trace writes `t` (2026-12-01T17:30:00.123456789Z), in epoch milliseconds."""
    m = _ISO.match(str(v or ""))
    if not m:
        return None
    y, mo, d, h, mi, s, frac = m.groups()
    base = datetime(int(y), int(mo), int(d), int(h), int(mi), int(s), tzinfo=timezone.utc).timestamp() * 1000
    return base + (float("0." + frac) * 1000 if frac else 0.0)


def duration(line: dict) -> float:
    v = line.get("latency_ms", line.get("ms"))
    return float(v) if isinstance(v, (int, float)) else 0.0


def is_call(line: dict) -> bool:
    return line.get("capture") == "llm_call"


def kind_of(lane: str) -> str:
    return re.split(r"[:/]", lane or "", maxsplit=1)[0]


def stage_of(line: dict) -> str:
    return line.get("stage") or kind_of(line.get("lane", "")) or line.get("seat", "?")


def usage(line: dict) -> tuple[int, int, int | None]:
    u = line.get("usage") or {}
    c = u.get("cached_tokens")
    return int(u.get("prompt_tokens") or 0), int(u.get("completion_tokens") or 0), (int(c) if isinstance(c, (int, float)) else None)


def own_questions(lines: list[dict]) -> dict[tuple[str, str], dict]:
    """The library's own questions (kind judge) by seat and by the server of its own a line names: calls, time, tokens, what each decided."""
    out: dict[tuple[str, str], dict] = {}
    for l in lines:
        if not is_call(l) or l.get("kind") != "judge":
            continue
        g = out.setdefault((str(l.get("seat", "?")), str(l.get("drive", ""))), {"calls": 0, "ms": 0.0, "prompt": 0, "written": 0, "decided": defaultdict(int)})
        prompt, written, _ = usage(l)
        g["calls"] += 1; g["ms"] += duration(l); g["prompt"] += prompt; g["written"] += written
        if l.get("decided"):
            g["decided"][str(l["decided"])] += 1
    return out


# ---- the shape ----

class Shape:
    """The steps of a run and what each needs: steps are the lines with a duration that are inside no other line."""

    def __init__(self, lines: list[dict]):
        self.lines = lines
        self.by_id = {l["id"]: l for l in lines if isinstance(l.get("id"), int)}
        inner = set()
        for l in lines:
            for i in l.get("inner") or []:
                inner.add(i)
        self.inner_ids = inner
        self.steps = sorted((l for l in lines if isinstance(l.get("id"), int) and l["id"] not in inner
                             and ("latency_ms" in l or "ms" in l) and isinstance(l.get("began"), (int, float))), key=lambda l: l["id"])
        self.step_ids = {s["id"] for s in self.steps}
        self.needs: dict[int, list[int]] = {}
        self.unknown_needs = 0
        last_in_lane: dict[str, int] = {}
        for s in self.steps:
            n = []
            prev = last_in_lane.get(s.get("lane", ""))
            if prev is not None and not s.get("free"):
                n.append(prev)
            for a in s.get("after") or []:
                if a in self.step_ids and a < s["id"]:
                    if a not in n:
                        n.append(a)
                else:
                    self.unknown_needs += 1
            self.needs[s["id"]] = n
            last_in_lane[s.get("lane", "")] = s["id"]

    def as_it_ran(self) -> float:
        if not self.steps:
            return 0.0
        return max(s["began"] + duration(s) for s in self.steps) - min(s["began"] for s in self.steps)

    def chain(self) -> tuple[float, list[int]]:
        """The longest chain of steps that each needed the one before: its length and its steps, first to last."""
        finish: dict[int, float] = {}
        best: dict[int, int | None] = {}
        for s in self.steps:
            before = max(self.needs[s["id"]], key=lambda n: finish[n], default=None)
            finish[s["id"]] = duration(s) + (finish[before] if before is not None else 0.0)
            best[s["id"]] = before
        if not finish:
            return 0.0, []
        end = max(finish, key=lambda i: (finish[i], -i))
        path = []
        at: int | None = end
        while at is not None:
            path.append(at)
            at = best[at]
        return finish[end], list(reversed(path))

    def at_most(self, places: int, calls_only: bool = False) -> float:
        """The run's length with at most `places` steps at once (with calls_only, model calls; tools beside freely)."""
        waiting = {s["id"]: len(self.needs[s["id"]]) for s in self.steps}
        users = defaultdict(list)
        for s in self.steps:
            for n in self.needs[s["id"]]:
                users[n].append(s["id"])
        ready = [i for i, c in waiting.items() if c == 0]
        heapq.heapify(ready)
        running: list[tuple[float, int]] = []
        busy = 0
        now = 0.0
        done = 0
        end = 0.0

        def holds(i: int) -> bool:
            return not calls_only or is_call(self.by_id[i])

        while ready or running:
            held = []
            while ready:
                i = heapq.heappop(ready)
                if holds(i) and busy >= places:
                    held.append(i)
                    continue
                if holds(i):
                    busy += 1
                heapq.heappush(running, (now + duration(self.by_id[i]), i))
            for i in held:
                heapq.heappush(ready, i)
            if not running:
                break
            now, i = heapq.heappop(running)
            if holds(i):
                busy -= 1
            done += 1
            end = max(end, now)
            for u in users[i]:
                waiting[u] -= 1
                if waiting[u] == 0:
                    heapq.heappush(ready, u)
        return end

    def inner_calls(self, line: dict) -> list[dict]:
        return [self.by_id[i] for i in line.get("inner") or [] if i in self.by_id and is_call(self.by_id[i])]


def minutes(ms: float) -> str:
    return f"{ms / 60000:.1f}"


def seconds(ms: float) -> str:
    return f"{ms / 1000:.1f}"


# ---- the servers what-if ----

def load_servers(path: str) -> list[dict]:
    with open(path, encoding="utf-8") as f:
        j = json.load(f)
    servers = j.get("servers", []) if isinstance(j, dict) else j
    out = []
    for s in servers:
        out.append({"name": str(s.get("name", f"server {len(out) + 1}")), "at_once": max(1, int(s.get("at_once", 1))),
                    "read": float(s.get("read_per_s", 0) or 0), "write": float(s.get("write_per_s", 0) or 0),
                    "shared": bool(s.get("shared", False)), "seats": [str(x) for x in s.get("seats", ["*"])]})
    return out


def server_for(line: dict, servers: list[dict]) -> dict | None:
    names = {line.get("seat", ""), line.get("stage", ""), line.get("drive", ""), kind_of(line.get("lane", ""))}
    for s in servers:
        if "*" in s["seats"] or names & set(s["seats"]):
            return s
    return None


def segments(shape: Shape, step: dict, servers: list[dict]) -> list[tuple]:
    """A step as the parts it holds a server for, in order: ("fixed", seconds) or ("model", server, seconds of work at full speed, timed)."""
    def call_parts(line: dict) -> list[tuple]:
        own = duration(line) - sum(duration(c) for c in shape.inner_calls(line))
        srv = server_for(line, servers)
        prompt, written, cached = usage(line)
        parts: list[tuple]
        if srv is None:
            parts = [("fixed", max(0.0, own) / 1000)]
        elif (prompt or written) and srv["read"] > 0 and srv["write"] > 0:
            fresh = prompt - cached if cached is not None else prompt
            parts = [("model", srv, max(0, fresh) / srv["read"] + written / srv["write"], True)]
        else:
            parts = [("model", srv, max(0.0, own) / 1000, False)]   # no token counts: its recorded time, on its server's place
        for c in shape.inner_calls(line):
            parts += call_parts(c)
        return parts

    if is_call(step):
        return call_parts(step)
    own = duration(step) - sum(duration(c) for c in shape.inner_calls(step))
    parts = [("fixed", max(0.0, own) / 1000)]
    for c in shape.inner_calls(step):
        parts += call_parts(c)
    return parts


def on_servers(shape: Shape, servers: list[dict]) -> tuple[float, dict]:
    """The run's length in seconds on these servers, by the recorded needs, and each server's busy seconds."""
    segs = {s["id"]: segments(shape, s, servers) for s in shape.steps}
    waiting = {s["id"]: len(shape.needs[s["id"]]) for s in shape.steps}
    users = defaultdict(list)
    for s in shape.steps:
        for n in shape.needs[s["id"]]:
            users[n].append(s["id"])
    at = {i: 0 for i in segs}
    now = 0.0
    fixed: dict[int, float] = {}             # step → when its fixed part ends
    running = {s["name"]: {} for s in servers}   # server → step → (work left, timed)
    line_up = {s["name"]: [] for s in servers}
    busy = {s["name"]: 0.0 for s in servers}
    by_name = {s["name"]: s for s in servers}
    finished = 0
    end = 0.0

    def start(first: int):
        """A step goes on from its current part: a fixed part runs, a model part takes its server's place or waits in line; a step with
        no part left ends, and the steps that waited only for it start."""
        nonlocal finished, end
        todo = [first]
        while todo:
            i = todo.pop()
            while at[i] < len(segs[i]) and segs[i][at[i]][0] == "fixed" and segs[i][at[i]][1] <= 0:
                at[i] += 1
            if at[i] >= len(segs[i]):
                finished += 1
                end = max(end, now)
                for u in reversed(users[i]):
                    waiting[u] -= 1
                    if waiting[u] == 0:
                        todo.append(u)
                continue
            seg = segs[i][at[i]]
            if seg[0] == "fixed":
                fixed[i] = now + seg[1]
                continue
            srv = seg[1]
            if len(running[srv["name"]]) < srv["at_once"]:
                running[srv["name"]][i] = [seg[2], seg[3]]
            else:
                line_up[srv["name"]].append(i)

    for s in shape.steps:
        if waiting[s["id"]] == 0:
            start(s["id"])

    def rate(name: str, timed: bool) -> float:
        """A shared server's speed is split between every call it runs, a call kept at its recorded time among them: that time is taken
        as its work at the server's full speed. (Until 2026-12-02 such a call ran at full speed beside the others, so a shared server did
        more than its whole work, and allowing it two calls at once made a run shorter than one at a time.)"""
        srv = by_name[name]
        n = len(running[name])
        return 1.0 / n if srv["shared"] and n > 0 else 1.0

    while fixed or any(running.values()):
        nxt = min(fixed.values(), default=float("inf"))
        for name, rs in running.items():
            for i, (left, timed) in rs.items():
                nxt = min(nxt, now + left / rate(name, timed))
        dt = nxt - now
        for name, rs in running.items():
            if rs:
                busy[name] += dt
            for i, w in rs.items():
                w[0] -= dt * rate(name, w[1])
        now = nxt
        ended = sorted(i for i, t in fixed.items() if t <= now + 1e-9)
        for i in ended:
            del fixed[i]
        for name, rs in running.items():
            for i in sorted(i for i, w in rs.items() if w[0] <= 1e-9):
                del rs[i]
                ended.append(i)
                if line_up[name]:
                    j = line_up[name].pop(0)
                    seg = segs[j][at[j]]
                    rs[j] = [seg[2], seg[3]]
        for i in sorted(ended):
            at[i] += 1
            start(i)
    return end, busy


# ---- what it prints ----

def report(lines: list[dict], servers_path: str | None, out=sys.stdout) -> int:
    if not lines:
        print("nothing to read: the file holds no line of a trace", file=out)
        return 2
    if not any(isinstance(l.get("id"), int) and "lane" in l for l in lines):
        return old_report(lines, servers_path, out)
    shape = Shape(lines)
    if not shape.steps:
        print("the trace holds no step with a time", file=out)
        return 2
    t0 = min(s["began"] for s in shape.steps)
    p = lambda *a: print(*a, file=out)

    p(f"{len(shape.steps)} steps ({sum(1 for s in shape.steps if is_call(s))} model calls, {sum(1 for s in shape.steps if s.get('capture') == 'tool')} tool actions), "
      f"{sum(1 for i in shape.inner_ids if i in shape.by_id)} lines inside them, {len(lines)} lines in all")

    # by stage
    stages: dict[str, list[dict]] = defaultdict(list)
    for s in shape.steps:
        stages[stage_of(s)].append(s)
    p("\nby stage (minutes from the run's start; model, tools, neither in minutes, summed over its steps; neither: its span with none of its steps running)")
    p(f"  {'stage':16s} {'began':>6s} {'ended':>6s} {'span':>6s} {'model':>7s} {'tools':>6s} {'neither':>7s} {'steps':>5s}")
    for name, ss in sorted(stages.items(), key=lambda kv: min(s["began"] for s in kv[1])):
        began = min(s["began"] for s in ss)
        ended = max(s["began"] + duration(s) for s in ss)
        model = tools = 0.0
        for s in ss:
            inner = sum(duration(c) for c in shape.inner_calls(s))
            if is_call(s):
                model += duration(s)
            else:
                model += inner
                tools += duration(s) - inner
        covered = 0.0
        cur_a = cur_b = None
        for a, b in sorted((s["began"], s["began"] + duration(s)) for s in ss):
            if cur_b is None or a > cur_b:
                if cur_b is not None:
                    covered += cur_b - cur_a
                cur_a, cur_b = a, b
            else:
                cur_b = max(cur_b, b)
        if cur_b is not None:
            covered += cur_b - cur_a
        p(f"  {name:16s} {minutes(began - t0):>6s} {minutes(ended - t0):>6s} {minutes(ended - began):>6s} {minutes(model):>7s} {minutes(tools):>6s} {minutes(ended - began - covered):>7s} {len(ss):5d}")

    # the cache
    cache_report(shape, p)

    # the lanes
    lanes: dict[str, list[dict]] = defaultdict(list)
    for s in shape.steps:
        lanes[s.get("lane", "")].append(s)
    p("\nthe lanes (seconds; first step from the run's start)")
    p(f"  {'lane':28s} {'steps':>5s} {'calls':>5s} {'tools':>5s} {'time':>8s} {'first':>8s} {'span':>8s}")
    for name, ss in sorted(lanes.items(), key=lambda kv: kv[1][0]["id"]):
        span = max(s["began"] + duration(s) for s in ss) - min(s["began"] for s in ss)
        p(f"  {name:28s} {len(ss):5d} {sum(1 for s in ss if is_call(s)):5d} {sum(1 for s in ss if not is_call(s)):5d} "
          f"{seconds(sum(duration(s) for s in ss)):>8s} {seconds(min(s['began'] for s in ss) - t0):>8s} {seconds(span):>8s}")

    own = own_questions(lines)
    if own:
        p("\nthe library's own questions, by seat (inside the steps above; drive: a server of its own)")
        p(f"  {'seat':16s} {'drive':12s} {'calls':>5s} {'time':>8s} {'prompt':>9s} {'written':>8s}  decided")
        for (seat, drive), g in sorted(own.items()):
            said = ", ".join(f"{k} {v}" for k, v in sorted(g["decided"].items())) or "-"
            p(f"  {seat:16s} {drive or '-':12s} {g['calls']:5d} {seconds(g['ms']):>8s} {g['prompt']:9d} {g['written']:8d}  {said}")

    ran = shape.as_it_ran()
    longest, path = shape.chain()
    p(f"\nas it ran:            {minutes(ran)} min ({seconds(ran)} s)")
    p(f"what the needs allow: {minutes(longest)} min ({seconds(longest)} s): the longest chain of steps that each needed the one before, everything else beside it")
    both = lambda ms: f"{minutes(ms)} min ({seconds(ms)} s)"
    p(f"with at most N at once        {'any step':>22s}   {'model calls only (tools beside)':>32s}")
    for n in (1, 2, 8):
        p(f"  {n:<26d} {both(shape.at_most(n)):>22s}   {both(shape.at_most(n, True)):>32s}")
    p(f"  {'as many as there are':26s} {both(longest):>22s}")
    p("  (steps' own time only: the program's work between steps and the waits for a turn's place are in no step)")
    if longest > ran + 1:
        p("  NOTE: the longest chain is longer than the run as it ran, which cannot be on one clock: the steps' times disagree (a test's")
        p("  clocks, a machine whose clock moved), and these lengths are not the run's")
    if shape.unknown_needs:
        p(f"  {shape.unknown_needs} need(s) name no step of this trace and were left out")

    p("\nthe longest chain, by lane, in order")
    groups: list[list] = []
    for i in path:
        s = shape.by_id[i]
        if groups and groups[-1][0] == s.get("lane", ""):
            groups[-1][1] += 1
            groups[-1][2] += duration(s)
        else:
            groups.append([s.get("lane", ""), 1, duration(s)])
    for lane, n, ms in groups:
        p(f"  {lane:28s} {n:4d} step(s) {seconds(ms):>8s} s")

    if servers_path:
        servers = load_servers(servers_path)
        length, busy = on_servers(shape, servers)
        p(f"\non the servers of {servers_path.rsplit('/', 1)[-1]}: {minutes(length * 1000)} min ({length:.1f} s); as it ran {minutes(ran)} min ({seconds(ran)} s). Tools and needs as recorded")
        for s in servers:
            p(f"  {s['name']:16s} at once {s['at_once']}, {'shared' if s['shared'] else 'each at full'} speed: busy {minutes(busy[s['name']] * 1000)} min")
        unplaced = sum(1 for s in shape.steps if is_call(s) and server_for(s, servers) is None)
        if unplaced:
            p(f"  {unplaced} call(s) no server takes kept their recorded time")
    return 0


def cache_report(shape: Shape, p) -> None:
    calls = [l for l in shape.lines if is_call(l)]
    if not any((l.get("usage") or {}) for l in calls):
        p("\nprompt tokens: the trace holds no usage")
        return
    def tally(ls):
        fresh = cached = unsaid = 0
        for l in ls:
            prompt, _, c = usage(l)
            if c is None:
                unsaid += prompt
            else:
                cached += c
                fresh += prompt - c
        return fresh, cached, unsaid
    p("\nprompt tokens (read afresh, from the server's cache, and where the server did not say)")
    p(f"  {'stage':16s} {'afresh':>10s} {'cache':>10s} {'not said':>10s}")
    by_stage = defaultdict(list)
    for l in calls:
        by_stage[stage_of(l)].append(l)
    for name, ls in sorted(by_stage.items()):
        f, c, u = tally(ls)
        p(f"  {name:16s} {f:10d} {c:10d} {u:10d}")
    by_lane = defaultdict(list)
    for s in shape.steps:
        if is_call(s):
            by_lane[s.get("lane", "")].append(s)
    p(f"\n  {'lane':28s} {'afresh':>10s} {'cache':>10s} {'not said':>10s}  turns that kept the earlier prompt at the front")
    for name, ls in sorted(by_lane.items(), key=lambda kv: kv[1][0]["id"]):
        f, c, u = tally(ls)
        judged, kept = kept_turns(ls)
        p(f"  {name:28s} {f:10d} {c:10d} {u:10d}  {f'{kept} of {judged}' if judged else '-'}")
    p(f"  (kept: a turn whose cached tokens are at least {int(KEPT_SHARE * 100)} % of the prompt tokens of the turn before it in its lane)")


def kept_turns(calls: list[dict]) -> tuple[int, int]:
    judged = kept = 0
    for before, now in zip(calls, calls[1:]):
        p_before, _, _ = usage(before)
        _, _, c = usage(now)
        if c is None or p_before <= 0:
            continue
        judged += 1
        if c >= KEPT_SHARE * p_before:
            kept += 1
    return judged, kept


def old_report(lines: list[dict], servers_path: str | None, out) -> int:
    p = lambda *a: print(*a, file=out)
    calls = [l for l in lines if is_call(l) and iso_ms(l.get("t")) is not None]
    p("This trace was written before the run's steps were recorded (no ids, no lanes, no tool lines). From it the script cannot tell")
    p("which step waited for which, how long the tools took, which call belongs to which worker, or how long the run would take with")
    p("steps beside one another; nor the calls a run made outside its two drives (the page check, the decline check), which it does")
    p("not hold. What it can tell, from each call's end and its latency:")
    if not calls:
        p("  no model call with a time")
        return 2
    starts = [iso_ms(l["t"]) - duration(l) for l in calls]
    ends = [iso_ms(l["t"]) for l in calls]
    t0 = min(starts)
    p(f"  {len(calls)} calls, from the first call's start to the last call's end {minutes(max(ends) - t0)} min; model time summed {minutes(sum(duration(l) for l in calls))} min")
    by_seat = defaultdict(list)
    for l in calls:
        by_seat[l.get("seat", "?")].append(l)
    p(f"  {'seat':16s} {'calls':>5s} {'began':>6s} {'ended':>6s} {'model':>7s} {'prompt':>10s} {'cache':>9s} {'written':>9s}")
    for seat, ls in sorted(by_seat.items(), key=lambda kv: min(iso_ms(l["t"]) - duration(l) for l in kv[1])):
        b = min(iso_ms(l["t"]) - duration(l) for l in ls) - t0
        e = max(iso_ms(l["t"]) for l in ls) - t0
        prompt = sum(usage(l)[0] for l in ls)
        cached = [usage(l)[2] for l in ls if usage(l)[2] is not None]
        p(f"  {seat:16s} {len(ls):5d} {minutes(b):>6s} {minutes(e):>6s} {minutes(sum(duration(l) for l in ls)):>7s} {prompt:10d} {(str(sum(cached)) if cached else 'not said'):>9s} {sum(usage(l)[1] for l in ls):9d}")
    if servers_path:
        p("  the servers what-if needs the recorded needs, which this trace does not hold")
    return 0


# ---- the worked cases ----

def _step(i, lane, began, ms, kind="call", after=None, free=False, usage_=None, seat="workers", stage=None, inner=None):
    l = {"id": i, "lane": lane, "began": began, "capture": "llm_call" if kind == "call" else "tool", "seat": seat}
    l["latency_ms" if kind == "call" else "ms"] = ms
    if after:
        l["after"] = after
    if free:
        l["free"] = True
    if usage_:
        l["usage"] = usage_
    if stage:
        l["stage"] = stage
    if inner:
        l["inner"] = inner
    return l


def check() -> int:
    """The cases worked by hand; a wrong number is said and the exit is 1."""
    wrong = []

    def same(what, got, want):
        if abs(got - want) > 1e-6:
            wrong.append(f"{what}: {got} where {want} was worked by hand")

    s = 1000
    case = [
        _step(1, "plan", 0, 10 * s, seat="plan", stage="plan"),
        _step(2, "worker:1.1", 10 * s, 20 * s, after=[1], stage="workers"),
        _step(3, "worker:1.2", 10 * s, 30 * s, after=[1], stage="workers"),
        _step(4, "worker:1.1", 30 * s, 5 * s, kind="tool", stage="workers"),
        _step(5, "worker:1.1", 35 * s, 8 * s, kind="tool", free=True, after=[2], stage="workers"),
        _step(6, "worker:1.1", 43 * s, 20 * s, after=[4], stage="workers"),
        _step(7, "critic", 63 * s, 10 * s, after=[6, 3], seat="critic", stage="critic"),
    ]
    sh = Shape(case)
    same("as it ran", sh.as_it_ran(), 73 * s)
    length, path = sh.chain()
    same("the longest chain", length, 68 * s)
    if path != [1, 2, 5, 6, 7]:
        wrong.append(f"the longest chain's steps: {path} where [1, 2, 5, 6, 7] was worked by hand")
    same("at most 1", sh.at_most(1), 103 * s)
    same("at most 2", sh.at_most(2), 73 * s)
    same("at most 8", sh.at_most(8), 68 * s)
    same("at most 1 model call, tools beside", sh.at_most(1, True), 90 * s)

    # two servers: the readers on a card whose speed is shared, the plan and the critic on a judge
    srv = [{"name": "card", "at_once": 2, "read": 1000.0, "write": 10.0, "shared": True, "seats": ["workers"]},
           {"name": "judge", "at_once": 1, "read": 2000.0, "write": 20.0, "shared": False, "seats": ["critic", "plan"]}]
    two = [
        _step(1, "plan", 0, 9000, seat="plan", stage="plan", usage_={"prompt_tokens": 2000, "completion_tokens": 20}),
        _step(2, "worker:1.1", 9000, 9000, after=[1], stage="workers", usage_={"prompt_tokens": 1000, "completion_tokens": 10, "cached_tokens": 0}),
        _step(3, "worker:1.2", 9000, 9000, after=[1], stage="workers", usage_={"prompt_tokens": 3000, "completion_tokens": 10, "cached_tokens": 2000}),
        _step(4, "worker:1.1", 18000, 1000, kind="tool", stage="workers"),
        _step(5, "critic", 19000, 9000, after=[4, 3], seat="critic", stage="critic", usage_={"prompt_tokens": 4000, "completion_tokens": 40}),
    ]
    got, busy = on_servers(Shape(two), srv)
    same("two servers, the card's speed shared", got, 11.0)
    same("the card's busy time", busy["card"], 4.0)
    srv[0]["shared"] = False
    got, _ = on_servers(Shape(two), srv)
    same("two servers, each call at the card's full speed", got, 9.0)

    # a shared card does the same work at most one call at a time or two at once: with nothing idle the two lengths are equal, a call with
    # no token counts among them (its recorded time is its work at full speed). By hand: A 2 s of work, B recorded 3 s, both ready at once;
    # one at a time 2 + 3 = 5 s; two at once, each at half speed, A ends at 4 s, B has 1 s left and ends at 5 s
    card = [{"name": "card", "at_once": 1, "read": 1000.0, "write": 10.0, "shared": True, "seats": ["*"]}]
    pair = [_step(1, "worker:1.1", 0, 9000, usage_={"prompt_tokens": 1000, "completion_tokens": 10, "cached_tokens": 0}),
            _step(2, "worker:1.2", 0, 3000)]
    got, _ = on_servers(Shape(pair), card)
    same("a shared card, one call at a time", got, 5.0)
    card[0]["at_once"] = 2
    got, busy = on_servers(Shape(pair), card)
    same("a shared card, two at once", got, 5.0)
    same("its busy time", busy["card"], 5.0)

    # the cache: a lane's turns, the second kept the first's prompt at the front, the third did not
    turns = [_step(1, "worker:1.1", 0, 1, usage_={"prompt_tokens": 1000, "completion_tokens": 5, "cached_tokens": 0}),
             _step(2, "worker:1.1", 1, 1, usage_={"prompt_tokens": 1500, "completion_tokens": 5, "cached_tokens": 1000}),
             _step(3, "worker:1.1", 2, 1, usage_={"prompt_tokens": 2000, "completion_tokens": 5, "cached_tokens": 900}),
             _step(4, "worker:1.1", 3, 1, usage_={"prompt_tokens": 2100, "completion_tokens": 5})]
    judged, kept = kept_turns(turns)
    same("turns judged", judged, 2)
    same("turns that kept the earlier prompt", kept, 1)

    # a step inside another is no step of its own, and its time is the outer step's
    nested = [_step(1, "worker:1.1", 0, 100), _step(2, "worker:1.1/page:1", 10, 30, seat="page-check"), _step(3, "worker:1.1", 100, 50, kind="tool", inner=[2])]
    nested.sort(key=lambda l: l["id"])
    sh = Shape(nested)
    same("steps, the inner line left out", len(sh.steps), 2)
    same("the chain with a page check inside a fetch", sh.chain()[0], 150)

    # the guard model's screen beside the page check: counted apart, by its seat and its server, with what it decided
    asked = [_step(4, "worker:1.1/page:1", 10, 5, seat="page-guard", usage_={"prompt_tokens": 900, "completion_tokens": 6}),
             _step(5, "worker:1.1/page:2", 20, 4, seat="page-guard", usage_={"prompt_tokens": 800, "completion_tokens": 8}),
             _step(6, "worker:1.1/page:2", 30, 40, seat="page-check")]
    for l, d in zip(asked, ["let through", "asked on", None]):
        l["kind"] = "judge"
        if d:
            l["drive"] = "page-guard"; l["decided"] = d
    own = own_questions(asked)
    guard, page = own.get(("page-guard", "page-guard"), {}), own.get(("page-check", ""), {})
    same("the guard's questions, apart from the page check's", guard.get("calls", 0), 2)
    same("the page check's questions", page.get("calls", 0), 1)
    same("the guard's prompt tokens", guard.get("prompt", 0), 1700)
    same("pages the guard let through", guard.get("decided", {}).get("let through", 0), 1)
    same("pages the guard asked on", guard.get("decided", {}).get("asked on", 0), 1)
    same("the guard's lines go to a server that takes page-guard", 1 if server_for(asked[0], [{"name": "guard", "seats": ["page-guard"]}, {"name": "card", "seats": ["*"]}])["name"] == "guard" else 0, 1)
    same("the page check's lines do not", 1 if server_for(asked[2], [{"name": "guard", "seats": ["page-guard"]}, {"name": "card", "seats": ["*"]}])["name"] == "card" else 0, 1)

    for w in wrong:
        print("WRONG:", w)
    print("worked cases:", "all as worked by hand" if not wrong else f"{len(wrong)} wrong")
    return 1 if wrong else 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("trace", nargs="?", help="a run's trace, catalog/traces/<job>.jsonl")
    ap.add_argument("--servers", help="a JSON file of model servers: the same run on them, by the recorded needs")
    ap.add_argument("--check", action="store_true", help="run the cases worked by hand")
    a = ap.parse_args()
    if a.check:
        return check()
    if not a.trace:
        ap.print_usage()
        return 2
    try:
        lines = read(a.trace)
    except OSError as e:
        print(f"cannot read {a.trace}: {e.strerror}")
        return 2
    return report(lines, a.servers)


if __name__ == "__main__":
    sys.exit(main())
