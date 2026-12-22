#!/usr/bin/env python3
"""Stage W evidence report (ADR-0051, W.5).

Reads the k6 summaries, ledger checks and drill outputs under docs/evidence/W/, the security
checklists and the findings register, and writes docs/evidence/W-report.md with SVG charts in
docs/evidence/W/charts/. Every result stands against its target from solution-design 4.12 with
the folder it was measured in; a target not yet measured in staging says so.

  scripts/w-report.py          write the report and charts
  scripts/w-report.py --check  fail if they differ from the evidence (make test)
"""
import dataclasses
import json
import pathlib
import re
import sys
from xml.sax.saxutils import escape

import yaml

REPORT = "docs/evidence/W-report.md"
EVIDENCE = "docs/evidence/W"
CHARTS = f"{EVIDENCE}/charts"
NOT_RUN = "Not run yet"

# Reference palette (dataviz skill, light mode): series hues in fixed order, text inks, chrome.
BLUE, ORANGE = "#257de0", "#f47230"
INK, INK2 = "#191919", "#666666"
TEXT_INKS = {INK, INK2}
GRID, AXIS, SURFACE = "#e7e7e7", "#c2c2c2", "#ffffff"
FONT = "system-ui, -apple-system, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif"


# ---------------------------------------------------------------------------------------------
# Reading the evidence
# ---------------------------------------------------------------------------------------------

def _kv(text):
    """key=value pairs from a run.txt or drill output; later keys win."""
    return dict(m.groups() for m in re.finditer(r"([a-z0-9_]+)=(\S+)", text))


def _metric(metrics, name, stat, default=None):
    m = metrics.get(name)
    if m is None:
        return default
    return m.get("values", m).get(stat, default)


@dataclasses.dataclass
class Run:
    folder: str
    rate: int
    worker: str
    approved: int
    not_approved: int
    dropped: int
    gateway_med: float
    gateway_p95: float
    gateway_p99: float
    tap_med: float
    tap_p95: float
    risk_p95: float | None
    ledger_payments: int
    ledger_credited: int
    ledger_balanced: bool
    thresholds_crossed: list
    ledger: dict
    mix: str = ""
    duration: str = ""
    workers: int = 0


def load_run(path):
    path = pathlib.Path(path)
    summary = json.loads((path / "k6-summary.json").read_text())["metrics"]
    ledger = json.loads((path / "ledger.json").read_text())
    info = _kv((path / "run.txt").read_text())
    run_text = (path / "run.txt").read_text()
    if "worker_parallelism" in info:
        worker = f"{info['worker_parallelism']} rows at once"
    elif "sequential" in run_text:
        worker = "one row at a time"
    else:
        worker = "-"
    risk = None
    metrics_file = path / "risk-engine-metrics.txt"
    if metrics_file.exists():
        m = re.search(r'facepal_risk_assessment_seconds\{[^}]*quantile="0.95"[^}]*\} (\S+)',
                      metrics_file.read_text())
        if m and float(m.group(1)) > 0:
            risk = float(m.group(1)) * 1000
    crossed = []
    for name, metric in summary.items():
        for expr, failed in (metric.get("thresholds") or {}).items():
            if failed:
                crossed.append(f"{name} {expr}")
    payments, credited = ledger.get("payments", 0), ledger.get("credited", 0)
    return Run(
        folder=path.name,
        rate=int(info.get("rate", 0)),
        worker=worker,
        approved=int(_metric(summary, "payments_approved", "count", 0)),
        not_approved=int(_metric(summary, "payments_not_approved", "count", 0)),
        dropped=int(_metric(summary, "dropped_iterations", "count", 0)),
        gateway_med=_metric(summary, "gateway_work", "med"),
        gateway_p95=_metric(summary, "gateway_work", "p(95)"),
        gateway_p99=_metric(summary, "gateway_work", "p(99)"),
        tap_med=_metric(summary, "tap_to_approved", "med"),
        tap_p95=_metric(summary, "tap_to_approved", "p(95)"),
        risk_p95=risk,
        ledger_payments=payments,
        ledger_credited=credited,
        ledger_balanced=ledger.get("problems") is None and payments == credited and payments > 0,
        thresholds_crossed=sorted(crossed),
        ledger=ledger,
        mix=info.get("mix", "").replace(",", "/"),
        duration=info.get("duration", ""),
        workers=int(info.get("worker_parallelism", 1 if "sequential" in run_text else 0)),
    )


@dataclasses.dataclass
class Finding:
    id: str
    severity: str
    status: str
    title: str


def parse_findings(text):
    rows = re.finditer(r"^\| (W\d-\d+) \| (\w+) \| (\w+) \| (.+?) \| .+? \|$", text, re.MULTILINE)
    return [Finding(*m.groups()) for m in rows]


def blocking(findings):
    """Findings that keep "no open critical or high findings" open."""
    return [f for f in findings if f.severity in ("Critical", "High") and f.status == "Open"]


def _tsv(path):
    lines = [line.split("\t") for line in path.read_text().splitlines() if line.strip()]
    return [dict(zip(lines[0], row)) for row in lines[1:]]


class Evidence:
    def __init__(self, root):
        root = pathlib.Path(root)
        ev = root / EVIDENCE
        self.loads = sorted(
            (load_run(p) for p in ev.glob("load-local-r*") if (p / "k6-summary.json").exists()),
            key=lambda r: (r.rate, r.workers, r.folder))
        self.unsummarised = sorted(
            p.name for p in ev.glob("load-local-r*") if not (p / "k6-summary.json").exists())
        self.chaos = load_run(ev / "chaos-local")
        self.chaos_events = _tsv(ev / "chaos-local/chaos-events.tsv")
        self.live = json.loads((ev / "live-local/live.json").read_text())
        self.live_rate = int(_kv((ev / "live-local/run.txt").read_text())["rate"])
        db = ev / "db-drills-local"
        self.latency = _tsv(db / "latency.tsv")
        self.restore = _kv((db / "restore/restore.txt").read_text())
        self.restore_run = load_run_drill(db / "restore")
        self.failover = _kv((db / "failover/failover.txt").read_text())
        self.failover_run = load_run_drill(db / "failover")
        tests = (ev / "security-local/go-test.txt").read_text()
        self.stack_pass = len(re.findall(r"^--- PASS", tests, re.MULTILINE))
        self.stack_fail = len(re.findall(r"^--- FAIL", tests, re.MULTILINE))
        self.checklists = {}
        for name in ("asvs", "masvs"):
            doc = yaml.safe_load((root / f"docs/security/{name}.yaml").read_text())
            counts = {}
            for req in doc["requirements"]:
                counts[req["verdict"]] = counts.get(req["verdict"], 0) + 1
            self.checklists[doc["standard"]] = counts
        self.findings = parse_findings((root / "docs/security/findings.md").read_text())

    @property
    def passing(self):
        """The highest-rate load run that crossed no threshold and balanced its ledger."""
        ok = [r for r in self.loads if not r.thresholds_crossed and r.ledger_balanced
              and r.dropped == 0]
        return max(ok, key=lambda r: r.rate)

    def load(self, folder):
        return next(r for r in self.loads if r.folder == folder)


def load_run_drill(path):
    """A drill's k6 run has no run.txt: give it an empty one."""
    path = pathlib.Path(path)
    summary = json.loads((path / "k6-summary.json").read_text())["metrics"]
    ledger = json.loads((path / "ledger.json").read_text())
    return {
        "approved": int(_metric(summary, "payments_approved", "count", 0)),
        "not_approved": int(_metric(summary, "payments_not_approved", "count", 0)),
        "credited": ledger.get("credited", 0),
        "payments": ledger.get("payments", 0),
        "balanced": (ledger.get("problems") is None
                     and ledger.get("credited") == ledger.get("payments")),
    }


# ---------------------------------------------------------------------------------------------
# Verdicts and the target table
# ---------------------------------------------------------------------------------------------

def verdict_below(value, limit):
    return "Met" if value is not None and value < limit else "Not met"


def verdict_live(live):
    """Met only when something was measured by a clock that can be trusted."""
    if not live["events"] or live["clock_behind"]:
        return "Not measured"
    return verdict_below(live["p95_ms"], live["target_ms"])


@dataclasses.dataclass
class Row:
    target: str
    value: str
    local: str
    where: str
    verdict: str
    staging: str = NOT_RUN


def _ms(v):
    return f"{v:,.1f} ms"


def _s(ms):
    return f"{ms / 1000:,.2f} s"


def _link(folder):
    return f"[{folder}](W/{folder}/)"


def targets(e):
    p = e.passing
    worst = max((r for r in e.loads if r.rate > p.rate), key=lambda r: r.gateway_p95)
    pct = float(e.chaos.ledger["unknown_resolved_within_60s_pct"])
    rto = float(e.failover["first_payment_credited_after_s"])
    missing = int(e.restore["payments_made_2s_before_point_missing"]) + int(
        e.restore["restored_rows_not_matching_live"])
    lost = e.failover_run["payments"] - e.failover_run["credited"]
    return [
        Row("Availability", "99.99% monthly",
            "Needs a month of production traffic; one machine cannot show it", "-",
            "Not measured"),
        Row("Risk decision", "p95 < 100 ms",
            f"p95 {_ms(p.risk_p95)} at {p.rate}/s (risk engine's own timer)", _link(p.folder),
            verdict_below(p.risk_p95, 100)),
        Row("Gateway work per payment", "p95 < 300 ms",
            f"p95 {_ms(p.gateway_p95)} at {p.rate}/s; {_ms(worst.gateway_p95)} at {worst.rate}/s, "
            "where the machine runs out of CPU", _link(p.folder),
            f"{verdict_below(p.gateway_p95, 300)} at {p.rate}/s"),
        Row("Tap to Approved", "median < 6 s",
            f"median {_s(p.tap_med)} at {p.rate}/s (p95 {_s(p.tap_p95)})", _link(p.folder),
            verdict_below(p.tap_med, 6000)),
        Row("Unknown iBURAQ status resolved", "99% within 60 s",
            f"{pct:.2f}% of {e.chaos.ledger['went_unknown']} within 60 s, slowest "
            f"{e.chaos.ledger['unknown_slowest_seconds']} s, under the chaos drill",
            _link("chaos-local"), "Met" if pct >= 99 else "Not met"),
        Row("Throughput", "2,000/s across 4 cells; 1,000/s per cell",
            f"{p.rate}/s on one 4-CPU machine passes every threshold; {worst.rate}/s does not",
            _link(p.folder), "Not measured at the target rate"),
        Row("RPO", "0",
            f"Restore: {missing} of {int(e.restore['payments_restored']):,} payments missing or "
            f"different. Failover: {lost} of {e.failover_run['payments']} lost",
            "[restore](W/db-drills-local/restore/), [failover](W/db-drills-local/failover/)",
            "Met" if missing == 0 and lost == 0 else "Not met"),
        Row("RTO", "< 5 min",
            f"First payment credited {rto:g} s after the primary was killed (PostgreSQL "
            "standby, not a site)", "[failover](W/db-drills-local/failover/)",
            "Met" if rto < float(e.failover["rto_target_s"]) else "Not met"),
        Row("Live event display", "< 2 s p95",
            f"p95 {_s(e.live['p95_ms'])} for {e.live['events']:,} events at {e.live_rate}/s, from the "
            "event to a signed-in viewer's live monitor, through Debezium and Kafka",
            _link("live-local"), verdict_live(e.live)),
    ]


def done_when(e):
    p = e.passing
    open_high = blocking(e.findings)
    return [
        ("Service level objectives met at 2,000 payments per second",
         f"Not yet: met at {p.rate}/s on one machine; 2,000/s is a staging run", NOT_RUN,
         "Open"),
        ("Site failover with no lost payment and recovery under 5 minutes",
         (f"Database failover: {e.failover_run['credited']} of {e.failover_run['payments']} "
          f"credited, first payment {e.failover['first_payment_credited_after_s']} s after the "
          "kill. A site needs staging"), NOT_RUN, "Open"),
        ("No open critical or high findings",
         ("Open: " + ", ".join(f"{f.id} ({f.severity})" for f in open_high)) if open_high
         else "None open", "-", "Open" if open_high else "Done"),
    ]


# ---------------------------------------------------------------------------------------------
# Charts: static SVG, one axis, light mode
# ---------------------------------------------------------------------------------------------

W, H = 720, 380
LEFT, RIGHT, TOP, BOTTOM = 68, 150, 90, 62


def _nice_ticks(top):
    raw = top / 5
    mag = 10 ** len(str(int(raw))) / 10 if raw >= 1 else 0.1
    for m in (1, 2, 2.5, 5, 10):
        if m * mag >= raw:
            step = m * mag
            break
    n = int(-(-top // step))
    return [step * i for i in range(n + 1)]


def _num(v):
    return f"{v:,.0f}" if v >= 10 or v == int(v) else f"{v:g}"


def _text(x, y, s, size=11, fill=INK2, anchor="start", weight=None):
    w = f' font-weight="{weight}"' if weight else ""
    return (f'<text x="{x:.1f}" y="{y:.1f}" font-size="{size}" fill="{fill}" '
            f'text-anchor="{anchor}"{w}>{escape(s)}</text>')


def _frame(title, subtitle, desc, body):
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" '
        f'viewBox="0 0 {W} {H}" font-family="{FONT}" role="img">\n'
        f"<title>{escape(title)}</title>\n<desc>{escape(desc)}</desc>\n"
        f'<rect width="{W}" height="{H}" fill="{SURFACE}"/>\n'
        + _text(LEFT - 52, 28, title, 15, INK, weight="600") + "\n"
        + _text(LEFT - 52, 48, subtitle, 12) + "\n" + body + "</svg>\n")


def _y_axis(ticks, y, label):
    out = ['<g class="y-axis">']
    for t in ticks:
        out.append(f'<line x1="{LEFT}" x2="{W - RIGHT}" y1="{y(t):.1f}" y2="{y(t):.1f}" '
                   f'stroke="{AXIS if t == 0 else GRID}" stroke-width="1"/>')
        out.append(_text(LEFT - 8, y(t) + 4, _num(t), anchor="end"))
    out.append(_text(LEFT - 52, TOP - 12, label))
    out.append("</g>")
    return "\n".join(out) + "\n"


def _reference(y, label):
    """A target line: dashed, secondary ink, full plot width, ends in its name and number."""
    return (f'<line x1="{LEFT}" x2="{W - RIGHT}" y1="{y:.1f}" y2="{y:.1f}" stroke="{INK2}" '
            f'stroke-width="1.5" stroke-dasharray="6 4"/>\n'
            + _text(W - RIGHT + 8, y + 4, label) + "\n")


def _bar(x, y0, y1, width, color):
    """A bar anchored to the baseline with 4px rounded data end."""
    r = min(4, (y0 - y1) / 2, width / 2)
    return (f'<path d="M{x:.1f},{y0:.1f} V{y1 + r:.1f} Q{x:.1f},{y1:.1f} {x + r:.1f},{y1:.1f} '
            f'H{x + width - r:.1f} Q{x + width:.1f},{y1:.1f} {x + width:.1f},{y1 + r:.1f} '
            f'V{y0:.1f} Z" fill="{color}"/>')


def bar_chart(title, subtitle, desc, labels, values, unit, target, target_label, fmt, show):
    """Vertical bars; `show(i, value)` picks the bars that get a value label."""
    top = max(max(values), target) * 1.08
    ticks = _nice_ticks(top)
    y0, y1 = H - BOTTOM, TOP
    y = lambda v: y0 - (v / ticks[-1]) * (y0 - y1)
    band = (W - RIGHT - LEFT) / len(values)
    width = min(56, band * 0.5)
    body = _y_axis(ticks, y, unit)
    for i, (lab, v) in enumerate(zip(labels, values)):
        cx = LEFT + band * (i + 0.5)
        body += _bar(cx - width / 2, y0, y(v), width, BLUE) + "\n"
        if show(i, v):
            body += _text(cx, y(v) - 6, fmt(v), 11, INK, "middle") + "\n"
        for j, part in enumerate(lab.split("\n")):
            body += _text(cx, y0 + 18 + 14 * j, part, 11, INK2 if j else INK, "middle") + "\n"
    body += _reference(y(target), target_label)
    return _frame(title, subtitle, desc, body)


def line_chart(title, subtitle, desc, xs, xlabel, series, unit, target, target_label):
    top = max(max(max(ys) for _, _, ys in series), target) * 1.08
    ticks = _nice_ticks(top)
    xticks = _nice_ticks(max(xs))
    y0, y1 = H - BOTTOM, TOP
    x = lambda v: LEFT + 12 + (v / xticks[-1]) * (W - RIGHT - LEFT - 24)
    y = lambda v: y0 - (v / ticks[-1]) * (y0 - y1)
    body = _y_axis(ticks, y, unit)
    for t in xticks:
        body += _text(x(t), y0 + 18, _num(t), anchor="middle") + "\n"
    body += _text((LEFT + W - RIGHT) / 2, y0 + 40, xlabel, anchor="middle") + "\n"
    body += _reference(y(target), target_label)
    legend_x = LEFT
    for name, color, ys in series:
        pts = " ".join(f"{x(a):.1f},{y(b):.1f}" for a, b in zip(xs, ys))
        body += (f'<polyline points="{pts}" fill="none" stroke="{color}" stroke-width="2" '
                 'stroke-linejoin="round"/>\n')
        for a, b in zip(xs, ys):
            body += (f'<circle cx="{x(a):.1f}" cy="{y(b):.1f}" r="4" fill="{color}" '
                     f'stroke="{SURFACE}" stroke-width="2"/>\n')
        body += _text(x(xs[-1]) + 10, y(ys[-1]) + 4, f"{name} {_num(ys[-1])}", 11, INK) + "\n"
        body += (f'<rect x="{legend_x}" y="{TOP - 30}" width="12" height="12" rx="2" '
                 f'fill="{color}"/>\n' + _text(legend_x + 18, TOP - 20, name, 11, INK) + "\n")
        legend_x += 30 + 7 * len(name)
    return _frame(title, subtitle, desc, body)


def hbar_chart(title, subtitle, desc, labels, values, unit, ref, ref_label):
    left = 170
    top = max(max(values), ref) * 1.1
    ticks = _nice_ticks(top)
    x0, x1 = left, W - RIGHT
    x = lambda v: x0 + (v / ticks[-1]) * (x1 - x0)
    band = (H - BOTTOM - TOP) / len(values)
    height = min(22, band * 0.6)
    body = '<g class="y-axis">\n'
    for i, lab in enumerate(labels):
        cy = TOP + band * (i + 0.5)
        body += _text(left - 10, cy + 4, lab, 11, INK, "end") + "\n"
    body += (f'<line x1="{x0}" x2="{x0}" y1="{TOP}" y2="{H - BOTTOM}" stroke="{AXIS}"/>\n'
             "</g>\n")
    for t in ticks:
        if t:
            body += (f'<line x1="{x(t):.1f}" x2="{x(t):.1f}" y1="{TOP}" y2="{H - BOTTOM}" '
                     f'stroke="{GRID}"/>\n')
        body += _text(x(t), H - BOTTOM + 18, _num(t), anchor="middle") + "\n"
    body += _text((x0 + x1) / 2, H - BOTTOM + 40, unit, anchor="middle") + "\n"
    for i, v in enumerate(values):
        cy = TOP + band * (i + 0.5)
        r = min(4, height / 2)
        x_end = x(v)
        body += (f'<path d="M{x0},{cy - height / 2:.1f} H{x_end - r:.1f} '
                 f'Q{x_end:.1f},{cy - height / 2:.1f} {x_end:.1f},{cy - height / 2 + r:.1f} '
                 f'V{cy + height / 2 - r:.1f} Q{x_end:.1f},{cy + height / 2:.1f} '
                 f'{x_end - r:.1f},{cy + height / 2:.1f} H{x0} Z" fill="{BLUE}"/>\n')
        body += _text(x_end + 6, cy + 4, f"{_num(v)} s", 11, INK) + "\n"
    body += (f'<line x1="{x(ref):.1f}" x2="{x(ref):.1f}" y1="{TOP - 8}" y2="{H - BOTTOM}" '
             f'stroke="{INK2}" stroke-width="1.5" stroke-dasharray="6 4"/>\n'
             + _text(x(ref), TOP - 14, ref_label, anchor="middle") + "\n")
    return _frame(title, subtitle, desc, body)


def _run_label(r):
    worker = {"one row at a time": "worker: 1 row", "-": ""}.get(
        r.worker, "worker: " + r.worker.replace(" at once", ""))
    return f"{r.rate}/s\n{worker}"


def charts(e):
    runs = e.loads
    labels = [_run_label(r) for r in runs]
    durations = {r.duration for r in runs}
    best = runs.index(e.passing)
    where = "Local: 4 CPUs, 15 GB, every service and k6 on one machine." + (
        f" Runs of {durations.pop().replace('m', ' minutes')}." if len(durations) == 1 else "")
    subtitle = where
    out = {}
    out["load-gateway-work.svg"] = bar_chart(
        "Gateway work p95 by payment rate", subtitle,
        "Gateway work p95 per local load run: "
        + "; ".join(f"{r.rate}/s {r.worker}: {r.gateway_p95:.1f} ms" for r in runs),
        labels, [r.gateway_p95 for r in runs], "ms", 300, "target 300 ms",
        lambda v: f"{v:,.0f}", lambda i, v: i == best or v >= 300)
    out["load-tap-to-approved.svg"] = bar_chart(
        "Tap to Approved median by payment rate", subtitle,
        "Tap to Approved median per local load run: "
        + "; ".join(f"{r.rate}/s {r.worker}: {r.tap_med / 1000:.2f} s" for r in runs),
        labels, [r.tap_med / 1000 for r in runs], "seconds", 6, "target 6 s",
        lambda v: f"{v:.2f}", lambda i, v: i == best or v >= 6)
    xs = [float(r["rtt_held_ms"]) for r in e.latency]
    out["db-latency.svg"] = line_chart(
        "Gateway work as each database round trip gets slower",
        "Local: PostgreSQL behind a delay proxy, 5 payments a second, 302 payments a point.",
        "Gateway work median and p95 by added round-trip time: "
        + "; ".join(f"+{r['rtt_held_ms']} ms: {r['gateway_work_med_ms']} / "
                    f"{r['gateway_work_p95_ms']} ms" for r in e.latency),
        xs, "Round trip added to every database call (ms)",
        [("median", BLUE, [float(r["gateway_work_med_ms"]) for r in e.latency]),
         ("p95", ORANGE, [float(r["gateway_work_p95_ms"]) for r in e.latency])],
        "ms", 300, "target p95 300 ms")
    out["chaos-recovery.svg"] = hbar_chart(
        "Seconds from kill to ready, per component",
        f"Local chaos drill at {e.chaos.rate} payments a second; each process was down 5 s.",
        "Seconds from kill to ready: "
        + "; ".join(f"{c['component']} {c['ready_after_s']} s" for c in e.chaos_events),
        [c["component"] for c in e.chaos_events],
        [float(c["ready_after_s"]) for c in e.chaos_events],
        "seconds after the kill", 5, "killed for 5 s")
    return {f"{CHARTS}/{k}": v for k, v in out.items()}


# ---------------------------------------------------------------------------------------------
# The report
# ---------------------------------------------------------------------------------------------

def _table(head, rows):
    lines = ["| " + " | ".join(head) + " |", "|" + "---|" * len(head)]
    lines += ["| " + " | ".join(str(c) for c in row) + " |" for row in rows]
    return "\n".join(lines)


def _chart(name, alt):
    return f"![{alt}](W/charts/{name})"


def report(e):
    p = e.passing
    open_high = blocking(e.findings)
    c = e.chaos
    attempted = c.approved + c.not_approved
    load_rows = []
    for r in e.loads:
        load_rows.append([
            _link(r.folder), f"{r.rate}/s", r.worker,
            f"{r.ledger_credited:,} of {r.ledger_payments:,}" + ("" if r.ledger_balanced
                                                                 else " (not balanced)"),
            r.dropped, f"{r.gateway_med:.1f} / {r.gateway_p95:.1f} / {r.gateway_p99:.1f}",
            f"{_s(r.tap_med)} / {_s(r.tap_p95)}",
            _ms(r.risk_p95) if r.risk_p95 else "-",
            ", ".join(f"`{t}`" for t in r.thresholds_crossed) or "none",
        ])
    for folder in e.unsummarised:
        load_rows.append([_link(folder), folder.split("-r")[-1] + "/s", "-",
                          "no summary: see NOTE.md", "-", "-", "-", "-", "run killed"])
    lat_rows = [[f"+{r['rtt_held_ms']} ms", r["gateway_round_trips_in_series"],
                 f"{r['gateway_work_med_ms']} / {r['gateway_work_p95_ms']}",
                 (f"{int(r['tap_to_approved_med_ms']) / 1000:.2f} s / "
                  f"{int(r['tap_to_approved_p95_ms']) / 1000:.2f} s"),
                 r["payments"], r["ledger"],
                 verdict_below(float(r["gateway_work_p95_ms"]), 300)] for r in e.latency]
    sev_order = ["Critical", "High", "Medium", "Low"]
    statuses = sorted({f.status for f in e.findings}, key=["Open", "Fixed", "Accepted"].index)
    find_rows = [[s] + [sum(1 for f in e.findings if f.severity == s and f.status == st)
                        for st in statuses] for s in sev_order]
    verdicts = ["test", "manual", "na", "finding", "deleted"]
    check_rows = [[std] + [counts.get(v, 0) for v in verdicts] + [sum(counts.values())]
                  for std, counts in e.checklists.items()]

    finished = [*e.loads, c]
    all_balanced = (all(r.ledger_balanced for r in finished) and e.restore_run["balanced"]
                    and e.failover_run["balanced"])
    money = ("no payment was lost or doubled in any run that finished: every load run, the chaos "
             "drill and both database drills balanced their ledger" if all_balanced else
             "**a ledger check found a lost or doubled payment**; see the tables below")
    md = f"""# Stage W evidence report

Written by `scripts/w-report.py` from the outputs in [docs/evidence/W/](W/); do not edit it by
hand. After a new run, `make w-report` rewrites it and the charts, and `make test` fails while
they are out of date (ADR-0051, W.5).

Every figure says where it was measured, as ADR-0051 decided:

- **Local**: one container with 4 CPUs and 15 GB, every service as a local process with
  PostgreSQL, the simulators and k6 on the same machine. It shows what the code does.
- **Staging**: four cells on Kubernetes in two sites and a tie-breaker, YugabyteDB across the
  three locations. It shows what the platform does. No staging run has been made yet, so every
  staging cell below says "{NOT_RUN}".

## Where stage W stands

{_table(["Done when", "Local", "Staging", "State"], done_when(e))}

Stage W is not done. On one machine at {p.rate} payments a second the code meets every target
that can be measured there, and {money}. The 2,000 a second and site-loss items need staging,
and {", ".join(f.id for f in open_high) or "no high or critical finding"} is still open.

## Results against the targets of solution design 4.12

{_table(["Target", "Value", "Local result", "Where", "Local", "Staging"],
        [[r.target, r.value, r.local, r.where, r.verdict, r.staging] for r in targets(e)])}

## Load (W.1)

k6 runs the in-store, online and refund scenarios at a constant arrival rate (in-store/online/refunds {p.mix}).
After each run the ledger check proves that every accepted payment is final and that the bank
simulator's balances moved by exactly the credits less the refunds.

{_chart("load-gateway-work.svg", "Gateway work p95 by payment rate")}

{_chart("load-tap-to-approved.svg", "Tap to Approved median by payment rate")}

{_table(["Run", "Rate", "Engine worker", "Credited", "Dropped", "Gateway work ms (med / p95 / p99)",
         "Tap to Approved (med / p95)", "Risk p95", "k6 thresholds crossed"], load_rows)}

- {p.rate} a second is the highest local rate that crosses no threshold. Above it the machine
  runs out of CPU: gateway work p95 passes 300 ms whatever the worker setting, while the money
  stays right.
- The run with the worker driving one row at a time is the reason for the parallel worker
  (ADR-0051, As built): its tap to Approved median crossed 6 s.
- At 50 a second the dev Vault timed out and k6 was killed for memory; there is no summary to
  report (`load-local-r50/NOTE.md`).
- {NOT_RUN} in staging: 1,000 a second in one cell and 2,000 a second across four.

## Failure (W.2)

Locally, `tests/load/run-chaos.sh` kills one process at a time under load for 5 s and restarts
it, and arms iBURAQ to drop the accept for every 10th payer so status inquiries run through the
failures. The LitmusChaos experiments for pod, node, cell and site loss in `platform/chaos/`
are for staging: {NOT_RUN.lower()}.

{_chart("chaos-recovery.svg", "Seconds from kill to ready, per component")}

| Measure | Result |
|---|---|
| Payments accepted and credited | {c.ledger_credited:,} of {c.ledger_payments:,}, ledger {"balanced" if c.ledger_balanced else "not balanced"} |
| Taps not approved while a process was down | {c.not_approved:,} of {attempted:,} ({100 * c.not_approved / attempted:.1f}%); no money moved for them |
| Unknown iBURAQ statuses resolved within 60 s | {c.ledger["unknown_resolved_within_60s_pct"]}% of {c.ledger["went_unknown"]}, slowest {c.ledger["unknown_slowest_seconds"]} s |
| Gateway work (med / p95 / p99) | {c.gateway_med:.1f} / {c.gateway_p95:.1f} / {c.gateway_p99:,.1f} ms |
| Tap to Approved (med / p95) | {_s(c.tap_med)} / {_s(c.tap_p95)} |

Where measured: {_link("chaos-local")}. The taps refused while a process restarts are the
price of one replica per service locally; the service chart runs at least two
(`platform/charts/facepal-service/values.yaml`).

## Database drills (W.3)

Local drills run against PostgreSQL behind `tests/load/dbproxy`, which adds a round-trip delay
or switches to a promoted standby. The three-location YugabyteDB measurement, which closes
ADR-0003's open point on synchronous replication, is {NOT_RUN.lower()} in staging.

{_chart("db-latency.svg", "Gateway work as each database round trip gets slower")}

{_table(["Round trip added", "Round trips in series", "Gateway work ms (med / p95)",
         "Tap to Approved (med / p95)", "Payments", "Ledger", "Gateway target"], lat_rows)}

- **Restore to a named point** ([restore](W/db-drills-local/restore/)): {restore_text(e)}
- **Failover** ([failover](W/db-drills-local/failover/)): {failover_text(e)}

## Security (W.4)

{_table(["Checklist", "Test", "Manual", "Not applicable", "Finding", "Withdrawn", "Total"],
        check_rows)}

Stack checks against the running local services: {e.stack_pass} passed, {e.stack_fail} failed
([security-local](W/security-local/go-test.txt)). Findings
([register](../security/findings.md)):

{_table(["Severity"] + statuses, find_rows)}

{_open_findings(e)}

A penetration test of staging and MASVS checks on real devices are {NOT_RUN.lower()}.
"""
    return md


def restore_text(e):
    r = e.restore
    run = e.restore_run
    return (f"{int(r['payments_restored']):,} payments restored of "
            f"{int(r['payments_live_just_before']):,} live at the mark; "
            f"{r['restored_rows_not_matching_live']} differ from the live database and "
            f"{r['payments_made_2s_before_point_missing']} made in the 2 s before the mark are "
            f"missing. Restore took {r['restore_seconds']} s from a "
            f"{r['base_backup_mb']} MB base backup, under load ({run['credited']} of "
            f"{run['payments']} credited, ledger "
            f"{'balanced' if run['balanced'] else 'not balanced'}).")


def failover_text(e):
    f, run = e.failover, e.failover_run
    refused = run["not_approved"]
    tail = (f"; {refused} tap{'s were' if refused != 1 else ' was'} refused because its request "
            "was on the killed connection" if refused else "")
    return (f"synchronous standby (`{f['standby_sync_state']}`), primary killed with `kill -9`, "
            f"switched after {f['promoted_and_switched_after_s']} s, first payment credited "
            f"{f['first_payment_credited_after_s']} s after the kill (target "
            f"{int(f['rto_target_s']) // 60} minutes). {run['credited']} of {run['payments']} "
            f"credited, ledger {'balanced' if run['balanced'] else 'not balanced'}{tail}.")


def _open_findings(e):
    rows = [[f.id, f.severity, f.title] for f in e.findings if f.status == "Open"]
    if not rows:
        return "No finding is open."
    return "Open findings:\n\n" + _table(["ID", "Severity", "Finding"], rows)


def build(root):
    e = Evidence(root)
    out = {REPORT: report(e)}
    out.update(charts(e))
    return out


def main(argv):
    root = pathlib.Path(__file__).resolve().parent.parent
    out = build(root)
    if "--check" in argv:
        stale = [p for p, body in out.items()
                 if not (root / p).exists() or (root / p).read_text() != body]
        if stale:
            print("out of date, run `make w-report`: " + ", ".join(stale), file=sys.stderr)
            return 1
        print(f"{REPORT} and {len(out) - 1} charts are current")
        return 0
    for path, body in out.items():
        (root / path).parent.mkdir(parents=True, exist_ok=True)
        (root / path).write_text(body)
        print(f"wrote {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
