#!/usr/bin/env python3
"""The daily pilot summary (stage Z.2, ADR-0057).

Reads the reports the dashboard shows, as gateway-v1 ReportData files, for yesterday (`day/`)
and for the time since the bank's current rollout step began (`step/`), and writes
`<bank>-<day>.md`: volumes, declines by reason, face checks by step and device group, fraud,
genuine customers declined, exceptions and integrations, then proposals.

It proposes, never applies: the next rollout step, staying, stepping back, or reviewing a face
check threshold, each with the evidence behind it and the change people would make. It writes
nothing but the summary. Reports are aggregates; the summary holds nothing else.

  ops/pilot/pilot_summary.py --bank sbka --day 2027-03-10 --reports DIR --out DIR [--rollout FILE]

--rollout is the bank's live rollout as the dashboard shows it (GET /api/integrations/sdk, or
gateway-v1 getSdkSettings). Once a change was made on the dashboard (version above 0) its share,
groups and kill switch outrank the tenant file's (ADR-0060), so they are what is checked and what
a proposal tells people to change, on the dashboard. Version 0 means the tenant file alone.
"""
import argparse
import datetime as dt
import json
import re
import sys
from decimal import Decimal
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
REPORTS = ("RP-01", "RP-03", "RP-05", "RP-09", "RP-10", "RP-11", "RP-16", "RP-17", "RP-30")
STEPS = ("capture", "geometry", "rppg", "deepfake", "match", "signing")
# Which tenant face_check threshold a failed step or reason code answers to.
THRESHOLD_FOR = {"rppg": "min_rppg", "match": "min_match", "deepfake": "max_deepfake",
                 "geometry": "min_liveness", "capture": "min_liveness", "liveness": "min_liveness"}
# The SDK's built-in floors (sdk/android/core Thresholds.BUILT_IN, sdk/ios the same): the phone
# never applies anything looser, so a proposal never goes past them.
FLOORS = {"min_match": "0.85", "min_liveness": "0.85", "min_rppg": "0.50", "max_deepfake": "0.20"}
DECIMAL = re.compile(r"^-?[0-9]+(\.[0-9]+)?$")


class Refused(Exception):
    """An input the summary will not work from."""


def dec(s) -> Decimal:
    if s is None or not DECIMAL.match(str(s)):
        raise ValueError(f"not a decimal string: {s!r}")
    return Decimal(str(s))


def money_sum(values) -> str:
    total = sum((dec(v) for v in values), Decimal("0.00"))
    return str(total.quantize(Decimal("0.01")))


def rate(part: int, whole: int) -> str:
    return str((Decimal(part) / Decimal(whole)).quantize(Decimal("0.0001"))) if whole else "0.0000"


def threshold_step(key: str, current: str, step: str = "0.02"):
    """The threshold one step looser, never past the SDK floor; None when already at it."""
    cur, floor, s = dec(current), dec(FLOORS[key]), dec(step)
    if key.startswith("min_"):
        new = max(cur - s, floor)
        return None if new >= cur else f"{new:.2f}"
    new = min(cur + s, floor)
    return None if new <= cur else f"{new:.2f}"


def load_reports(folder: Path, start: str, end: str) -> dict:
    """Each report as a list of row dicts, refusing one for another period or report."""
    out = {}
    for rid in REPORTS:
        f = folder / f"{rid}.json"
        if not f.exists():
            raise Refused(f"{rid} missing in {folder}")
        data = json.loads(f.read_text())
        if data.get("report_id") != rid or (rid != "RP-05" and (data.get("from"), data.get("to")) != (start, end)):
            raise Refused(f"{rid} in {folder} is not the report for {start} to {end}")
        cols = data["columns"]
        out[rid] = [dict(zip(cols, row)) for row in data["rows"]]
    return out


def ints(rows, col) -> int:
    return sum(int(r[col]) for r in rows)


def evidence(r: dict, policy: dict) -> dict:
    """The figures the gates and proposals use, from one set of reports."""
    payments = ints(r["RP-01"], "payments")
    declined = ints(r["RP-17"], "declined")
    face = [x for x in r["RP-17"] if x["source"] == "face_check"]
    by_reason = {}
    for x in face:
        by_reason[x["reason_code"]] = by_reason.get(x["reason_code"], 0) + int(x["declined"])
    return {
        "payments": payments,
        "declined_genuine": declined,
        "wrongly_declined_rate": rate(declined, payments),
        "face_declines": by_reason,
        "value_lost": {x["currency"]: x["value_lost"] for x in r["RP-16"]},
        "availability": {x["service"]: x["availability"] for x in r["RP-30"]},
        "past_due": ints(r["RP-05"], "past_due"),
    }


def plain(d: dict) -> str:
    return ", ".join(f"{k} {v}" for k, v in d.items()) or "none"


def percent(step) -> int:
    return 0 if step == "staff" else int(step)


def label(step) -> str:
    return "staff" if step == "staff" else f"{step}%"


def diff(bank: str, old, new, live=None) -> str:
    if live:
        return (f"On the dashboard (Integrations, Change rollout, from change {live['version']}): share {percent(old)}% to "
                f"{percent(new)}%, a fraud manager approving.\n\n"
                f"```diff\n# ops/pilot/cohorts.yaml\n-  {bank}: {{step: {old}, since: ...}}\n+  {bank}: {{step: {new}, since: <the day it is applied>}}\n```")
    return (f"```diff\n# tenants/{bank}.yaml\n sdk:\n-  rollout_percent: {percent(old)}\n+  rollout_percent: {percent(new)}\n"
            f"# ops/pilot/cohorts.yaml\n-  {bank}: {{step: {old}, since: ...}}\n+  {bank}: {{step: {new}, since: <the day it is applied>}}\n```")


def proposals(bank: str, step, since: str, day: str, ev: dict, tenant: dict, policy: dict, live=None) -> list:
    g, ladder = policy["gates"], policy["ladder"]
    days = (dt.date.fromisoformat(day) - dt.date.fromisoformat(since)).days + 1
    at = ladder.index(step)
    lines = [f"Evidence for {label(step)} since {since} ({days} days): {ev['payments']} payments; "
             f"genuine customers declined {ev['declined_genuine']}, rate {ev['wrongly_declined_rate']} "
             f"(limit {g['max_wrongly_declined_rate']}); value lost {plain(ev['value_lost'])}; "
             f"availability {plain(ev['availability'])}; exceptions past due {ev['past_due']}."]
    out = []
    if live and live.get("kill_switch"):
        out.append((f"### Stay at {label(step)}: FacePal is switched off",
                    [f"Switched off for every customer on the dashboard (change {live['version']}, {live.get('changed_at', '')}). "
                     "No step is proposed until it is switched back on there.", *lines]))
        return out
    lost = {c: v for c, v in ev["value_lost"].items() if dec(v) > dec(g["max_value_lost"])}
    if lost and at > 0:
        out.append((f"### Propose: step {bank} back from {label(step)} to {label(ladder[at - 1])}",
                    [f"Customer funds were lost to fraud: {plain(lost)} (limit {g['max_value_lost']}). Find the cause with the "
                     "fraud lead before moving on; if it continues, the kill switch (`sdk.enabled: false`) is in "
                     "docs/runbooks/rollback.md.", *lines, diff(bank, step, ladder[at - 1], live)]))
        return out
    failed = []
    if dec(ev["wrongly_declined_rate"]) > dec(g["max_wrongly_declined_rate"]):
        failed.append(f"genuine customers declined {ev['wrongly_declined_rate']} over {g['max_wrongly_declined_rate']}")
    low = {s: a for s, a in ev["availability"].items() if dec(a) < dec(g["min_availability"])}
    if low:
        failed.append(f"availability under {g['min_availability']}: {plain(low)}")
    if ev["past_due"] > g["max_exceptions_past_due"]:
        failed.append(f"{ev['past_due']} exceptions past due")
    if lost:
        failed.append(f"funds lost {plain(lost)}")
    need_days, need_payments = policy["min_days"].get(step), policy["min_payments"].get(step)
    if step == ladder[-1]:
        out.append((f"### Stay at {label(step)}", ["The last step; nothing to propose.", *lines]))
    elif failed:
        out.append((f"### Stay at {label(step)}: limits not kept", [f"Not kept: {'; '.join(failed)}.", *lines]))
    elif days < need_days or ev["payments"] < need_payments:
        out.append((f"### Stay at {label(step)}", [f"{days} of {need_days} days, {ev['payments']} of {need_payments} payments.", *lines]))
    else:
        nxt = ladder[at + 1]
        out.append((f"### Propose: move {bank} from {label(step)} to {label(nxt)}",
                    [f"Every limit kept for {days} days (minimum {need_days}) over {ev['payments']} payments "
                     f"(minimum {need_payments}).", *lines, diff(bank, step, nxt, live)]))
    out += threshold_reviews(ev, tenant, policy)
    return out


def threshold_reviews(ev: dict, tenant: dict, policy: dict) -> list:
    g, tr = policy["gates"], policy["threshold_review"]
    if dec(ev["wrongly_declined_rate"]) <= dec(g["max_wrongly_declined_rate"]) or not ev["declined_genuine"]:
        return []
    out = []
    for reason, n in sorted(ev["face_declines"].items(), key=lambda kv: -kv[1]):
        key = THRESHOLD_FOR.get(reason)
        share = Decimal(n) / Decimal(ev["declined_genuine"])
        if not key or share < dec(tr["min_share_of_declines"]):
            continue
        current = f"{dec(str(tenant.get('face_check', {}).get(key, FLOORS[key]))):.2f}"
        new = threshold_step(key, current, tr["step"])
        body = [f"The {reason} step declined {n} of {ev['declined_genuine']} genuine customers "
                f"(share {share.quantize(Decimal('0.01'))}, at least {tr['min_share_of_declines']} asks for a review)."]
        if new is None:
            body.append(f"face_check.{key} is {current}, already at the SDK floor; look at the step itself with the ML lead.")
        else:
            body.append(f"Suggest {key} from {current} to {new}. A looser threshold lets more attacks through: "
                        "run the evaluation harness at the new value first.")
        body.append("A threshold change needs the fraud-lead's and the pilot bank's sign-off (tenants/<id>.yaml).")
        out.append((f"### Propose: review face_check.{key}", body))
    return out


def section(title, lines):
    return [f"## {title}", "", *lines, ""]


def render(bank, day, step, since, day_r, ev_step, props, policy) -> str:
    r = day_r
    md = [f"# Pilot summary: {bank}, {day}", "",
          f"Rollout: {label(step)} since {since}. From the reports the dashboard shows (aggregates only).", ""]
    vol = [f"- {x['currency']} {x['funding_source']}: {x['payments']} payments, {x['credited']} credited, {x['failed']} failed, "
           f"{x['in_progress']} in progress, success rate {x['success_rate']}, credited {x['credited_value']}" for x in r["RP-01"]]
    md += section("Volumes", [f"{ints(r['RP-01'], 'payments')} payments yesterday.", *vol])
    dec_rows = sorted(r["RP-03"], key=lambda x: -int(x["payments"]))
    md += section("Declines by reason", [f"- {x['status']} {x['reason_code']} at {x['station']}: {x['payments']} ({x['share_of_all']})" for x in dec_rows] or ["None."])
    face = []
    for x in r["RP-09"]:
        steps = ", ".join(f"{s} {x['failed_' + s]}" for s in STEPS)
        face.append(f"- {x['checks']} checks: pass {x['pass_rate']}, step-up {x['step_up_rate']}, fail {x['fail_rate']}; failed by step: {steps}")
    md += section("Face checks", face or ["None."])
    devices = [x for x in r["RP-11"] if int(x["checks"]) >= policy["min_device_checks"]]
    devices.sort(key=lambda x: -dec(x["fail_rate"]))
    md += section("Devices", [f"- {x['device_model']} ({x['os_version']}, SDK {x['sdk_version']}): {x['checks']} checks, fail rate {x['fail_rate']}, "
                              f"fraud attempts {x['fraud_attempts']}" for x in devices[:5]] or ["No device group with enough checks."])
    fraud = [f"- {x['fraud_type']} on {x['device_model']}: {x['attempts']}" for x in r["RP-10"]]
    fraud += [f"- {x['currency']} this month: {x['confirmed_payments']} confirmed fraud ({x['confirmed_value']}), "
              f"{x['saved_payments']} stopped ({x['value_saved']} saved), lost {x['value_lost']}" for x in r["RP-16"]]
    md += section("Fraud", fraud or ["None."])
    md += section("Genuine customers declined", [f"- {x['source']} {x['reason_code']}: declined {x['declined']}, held {x['held']}, stepped up {x['stepped_up']}" for x in r["RP-17"]] or ["None."])
    md += section("Exceptions", [f"- {x['type']} {x['age_band']}: {x['open']} open, {x['past_due']} past due" for x in r["RP-05"]] or ["None open."])
    md += section("Integrations", [f"- {x['service']}: {x['incidents']} incidents, {x['minutes_affected']} minutes affected, availability {x['availability']}" for x in r["RP-30"]])
    md += ["## Proposals", "", "Not applied: each is a change for people to review and make (ADR-0057).", ""]
    for title, body in props:
        md += [title, ""]
        for paragraph in body:
            md += [paragraph, ""]
    return "\n".join(md)


def live_rollout(path):
    """The dashboard's rollout, or None while the tenant file alone sets it (no file, or version 0)."""
    if path is None:
        return None
    r = json.loads(path.read_text())
    if not isinstance(r.get("version"), int) or r["version"] < 0:
        raise Refused(f"{path}: no version; save GET /api/integrations/sdk as it is")
    if r["version"] == 0:
        return None
    if not isinstance(r.get("rollout_percent"), int) or not isinstance(r.get("kill_switch"), bool):
        raise Refused(f"{path}: rollout_percent and kill_switch are needed")
    return r


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--bank", required=True)
    ap.add_argument("--day", required=True, help="yesterday, YYYY-MM-DD")
    ap.add_argument("--reports", required=True, type=Path, help="folder with day/ and step/ ReportData files")
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--tenants", type=Path, default=ROOT / "tenants")
    ap.add_argument("--cohorts", type=Path, default=ROOT / "ops/pilot/cohorts.yaml")
    ap.add_argument("--policy", type=Path, default=ROOT / "ops/pilot/rollout.yaml")
    ap.add_argument("--rollout", type=Path, help="the live rollout JSON from the dashboard (ADR-0060)")
    a = ap.parse_args(argv)
    try:
        policy = yaml.safe_load(a.policy.read_text())
        cohort = (yaml.safe_load(a.cohorts.read_text()).get("banks") or {}).get(a.bank)
        if not cohort:
            raise Refused(f"{a.bank} is not in {a.cohorts}")
        step, since = cohort["step"], str(cohort["since"])
        if step not in policy["ladder"]:
            raise Refused(f"{a.bank}: step {step} is not on the ladder {policy['ladder']}")
        tenant = yaml.safe_load((a.tenants / f"{a.bank}.yaml").read_text())
        live = live_rollout(a.rollout)
        sdk, where = tenant["sdk"], "tenants file"
        if live:
            sdk, where = {**sdk, "rollout_percent": live["rollout_percent"], "cohorts": live.get("cohorts") or []}, \
                f"the dashboard (change {live['version']})"
        if sdk["rollout_percent"] != percent(step):
            raise Refused(f"{a.bank}: {where} says sdk.rollout_percent {sdk['rollout_percent']}, "
                          f"cohorts file says step {step}; fix one in a reviewed change")
        if step == "staff" and "staff" not in (sdk.get("cohorts") or []):
            raise Refused(f"{a.bank}: the staff step needs sdk.cohorts to list staff (ADR-0058), per {where}; nobody can pay otherwise")
        day_r = load_reports(a.reports / "day", a.day, a.day)
        step_r = load_reports(a.reports / "step", since, a.day)
        ev = evidence(step_r, policy)
        props = proposals(a.bank, step, since, a.day, ev, tenant, policy, live)
        a.out.mkdir(parents=True, exist_ok=True)
        (a.out / f"{a.bank}-{a.day}.md").write_text(render(a.bank, a.day, step, since, day_r, ev, props, policy))
    except (Refused, ValueError, KeyError) as e:
        print(f"pilot summary refused: {e}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
