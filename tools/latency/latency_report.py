#!/usr/bin/env python3
"""延遲紀錄分析 (ADR-046).

Reads the 延遲紀錄 file shared from the phone app (Android or iPhone; one or several sessions in
one file) and explains where captions were late: on the phone (audio waiting to be sent or
decoded) or after the audio left the phone (network and the cloud service).

    python3 tools/latency/latency_report.py 延遲紀錄_2026-11-29_2030.csv
    python3 tools/latency/latency_report.py log.csv --chart out.png   # needs matplotlib
    python3 tools/latency/latency_report.py log.csv --tz 8 --slow 2

Standard library only (matplotlib only for --chart). Times are shown in the --tz offset
(default +8, Taiwan).
"""
from __future__ import annotations

import argparse
import math
import sys
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone

MAGIC = "captions-latency v1"


@dataclass
class Sample:
    at_ms: int
    elapsed: float
    final: bool
    first: bool
    sent: float
    result_end: float | None
    backlog: float
    lag: float
    chars: int
    network: str

    @property
    def engine_lag(self) -> float:
        return max(0.0, self.lag - self.backlog)


@dataclass
class Session:
    info: dict[str, str] = field(default_factory=dict)
    samples: list[Sample] = field(default_factory=list)


def parse(text: str) -> list[Session]:
    sessions: list[Session] = []
    cur: Session | None = None
    for raw in text.splitlines():
        line = raw.strip().lstrip("﻿")
        if not line or line.startswith("at_ms,"):
            continue
        if line.startswith("#"):
            kv = line[1:].strip()
            if kv == MAGIC or cur is None:
                cur = Session()
                sessions.append(cur)
                if kv == MAGIC:
                    continue
            if "=" in kv:
                k, v = kv.split("=", 1)
                cur.info[k] = v
            continue
        f = line.split(",")
        if len(f) < 10:
            continue
        if cur is None:
            cur = Session()
            sessions.append(cur)
        try:
            cur.samples.append(Sample(
                at_ms=int(f[0]), elapsed=float(f[1]), final=f[2] == "F", first=f[3] == "1",
                sent=float(f[4] or 0), result_end=float(f[5]) if f[5] else None,
                backlog=float(f[6] or 0), lag=float(f[7]), chars=int(f[8] or 0), network=f[9],
            ))
        except ValueError:
            continue
    return [s for s in sessions if s.samples]


def counts(s: Sample) -> bool:
    """Same rule as the app: a finished line after text in progress is the engine waiting for the
    speaker to stop (and joining phrases), not a late caption; it is reported on its own."""
    return not s.final or s.first


def pct(values: list[float], p: float) -> float | None:
    if not values:
        return None
    v = sorted(values)
    return v[max(1, min(len(v), math.ceil(p * len(v)))) - 1]


def fmt(x: float | None) -> str:
    return "—" if x is None else f"{x:.2f}s"


def stretches(samples: list[Sample], slow: float) -> list[list[Sample]]:
    """Runs of consecutive updates at or above `slow` seconds."""
    out: list[list[Sample]] = []
    run: list[Sample] = []
    for s in samples:
        if s.lag >= slow:
            run.append(s)
        elif run:
            out.append(run)
            run = []
    if run:
        out.append(run)
    return out


def report(sessions: list[Session], tz: timezone, slow: float) -> str:
    def clock(ms: int) -> str:
        return datetime.fromtimestamp(ms / 1000, tz).strftime("%m-%d %H:%M:%S")

    lines: list[str] = []
    for i, s in enumerate(sessions, 1):
        info = s.info
        start = int(info.get("started_ms", s.samples[0].at_ms))
        live = [x for x in s.samples if counts(x)]
        finals = [x.lag for x in s.samples if not counts(x)]
        firsts = [x.lag for x in live if x.first]
        allv = [x.lag for x in live] or [0.0]
        lines.append(f"## 第 {i} 次：{clock(start)}，{info.get('engine', '?')}，{s.samples[-1].elapsed / 60:.1f} 分鐘")
        lines.append(f"   裝置 {info.get('device', '?')}（{info.get('os', '?')}），App {info.get('app', '?')}，"
                     f"手機降噪 {info.get('system_noise_suppression', '?')}，看電視 {info.get('tv_mode', '?')}，開始時網路 {info.get('network_at_start', '?')}")
        lines.append(f"   更新 {len(s.samples)} 次、{sum(x.final for x in s.samples)} 句")
        lines.append(f"   開口到出字（每句第一個字）：中位數 {fmt(pct(firsts, .5))}、P90 {fmt(pct(firsts, .9))}、最大 {fmt(max(firsts) if firsts else None)}")
        lines.append(f"   進行中的字：中位數 {fmt(pct(allv, .5))}、P90 {fmt(pct(allv, .9))}、最大 {fmt(max(allv))}")
        if finals:
            lines.append(f"   定稿（說完後等斷句，不算慢）：中位數 {fmt(pct(finals, .5))}、最大 {fmt(max(finals))}")
        if all(x.result_end is None for x in s.samples):
            lines.append("   （離線引擎只量得到手機排隊的時間，量不到模型本身多慢，數字不能直接和雲端比）")
        bl = [x.backlog for x in s.samples]
        el = [x.engine_lag for x in s.samples if x.result_end is not None]
        lines.append(f"   卡在手機（還沒送出/處理）：中位數 {fmt(pct(bl, .5))}、最大 {fmt(max(bl))}")
        if el:
            lines.append(f"   送出後（網路＋雲端）：中位數 {fmt(pct(el, .5))}、最大 {fmt(max(el))}")
        by_net: dict[str, list[float]] = {}
        for x in s.samples:
            by_net.setdefault(x.network, []).append(x.lag)
        lines.append("   依網路：" + "；".join(f"{k} 中位數 {fmt(pct(v, .5))}／最大 {fmt(max(v))}（{len(v)} 次）" for k, v in by_net.items()))
        runs = stretches(live, slow)
        lines.append(f"   慢 {slow:g} 秒以上：{len(runs)} 段")
        for r in runs[:20]:
            worst = max(r, key=lambda x: x.lag)
            where = "手機" if worst.backlog >= worst.lag / 2 else "網路/雲端"
            lines.append(f"     - {clock(r[0].at_ms)} 起 {(r[-1].at_ms - r[0].at_ms) / 1000:.1f} 秒，最慢 {worst.lag:.2f}s"
                         f"（手機 {worst.backlog:.2f}s、送出後 {worst.engine_lag:.2f}s，{worst.network}），主要卡在{where}")
        if len(runs) > 20:
            lines.append(f"     …另外 {len(runs) - 20} 段")
        lines.append("")
    return "\n".join(lines)


def chart(sessions: list[Session], path: str, tz: timezone) -> None:
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    fig, axes = plt.subplots(len(sessions), 1, figsize=(11, 2.8 * len(sessions)), squeeze=False)
    for ax, s in zip(axes[:, 0], sessions):
        t = [x.elapsed for x in s.samples]
        ax.fill_between(t, 0, [x.backlog for x in s.samples], step="post", color="#e07b39", alpha=0.6, label="phone (waiting)")
        ax.plot(t, [x.lag for x in s.samples], color="#2a6fdb", lw=1, label="total delay")
        ax.scatter([x.elapsed for x in s.samples if x.first], [x.lag for x in s.samples if x.first], s=10, color="#111", label="first word of a line", zorder=3)
        ax.axhline(3, color="#c00", lw=0.8, ls="--")
        start = datetime.fromtimestamp(int(s.info.get("started_ms", s.samples[0].at_ms)) / 1000, tz)
        ax.set_title(f"{start:%m-%d %H:%M}  {s.info.get('engine', '')}  {s.info.get('device', '')}", fontsize=9)
        ax.set_xlabel("seconds since start")
        ax.set_ylabel("delay (s)")
        ax.legend(fontsize=7, loc="upper right")
    fig.tight_layout()
    fig.savefig(path, dpi=130)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("files", nargs="+")
    ap.add_argument("--tz", type=float, default=8.0, help="UTC offset in hours for times (default 8)")
    ap.add_argument("--slow", type=float, default=3.0, help="seconds that count as slow (default 3)")
    ap.add_argument("--chart", help="write a PNG chart (needs matplotlib)")
    a = ap.parse_args(argv)
    sessions: list[Session] = []
    for f in a.files:
        with open(f, encoding="utf-8") as fh:
            sessions += parse(fh.read())
    if not sessions:
        print("沒有可分析的紀錄", file=sys.stderr)
        return 1
    tz = timezone(timedelta(hours=a.tz))
    print(report(sessions, tz, a.slow))
    if a.chart:
        chart(sessions, a.chart, tz)
        print(f"圖表：{a.chart}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
