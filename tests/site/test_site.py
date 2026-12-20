"""The project website (site/, ADR-0065): structure, links, facts and privacy, checked statically.

tests/site/smoke.mjs drives it in Chromium (scroll animations, no console errors, no sideways
scrolling at phone, tablet and desktop widths) when Node and Playwright are installed.
"""

import re
import shutil
import subprocess
from html.parser import HTMLParser
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
SITE = ROOT / "site"


class Page(HTMLParser):
    def __init__(self):
        super().__init__()
        self.tags = []  # (tag, attrs dict)
        self.text = []

    def handle_starttag(self, tag, attrs):
        self.tags.append((tag, dict(attrs)))

    def handle_startendtag(self, tag, attrs):
        self.tags.append((tag, dict(attrs)))

    def handle_data(self, data):
        self.text.append(data)


def page():
    p = Page()
    p.feed((SITE / "index.html").read_text(encoding="utf-8"))
    return p


def all_text():
    return "\n".join(f.read_text(encoding="utf-8") for f in SITE.rglob("*") if f.suffix in {".html", ".css", ".js", ".svg"})


def test_B1_the_page_declares_language_viewport_and_both_colour_schemes():
    p = page()
    html = [a for t, a in p.tags if t == "html"][0]
    assert html["lang"] == "en"
    metas = {a.get("name"): a.get("content") for t, a in p.tags if t == "meta"}
    assert "width=device-width" in metas["viewport"]
    assert metas["color-scheme"] == "light dark"
    assert len(metas["description"]) > 60
    assert any(a.get("lang") == "ar" and a.get("dir") == "rtl" for _, a in p.tags)


def test_B1_every_local_file_and_in_page_link_exists():
    p = page()
    ids = {a["id"] for _, a in p.tags if "id" in a}
    for tag, a in p.tags:
        for attr in ("href", "src"):
            v = a.get(attr)
            if not v or v.startswith(("https://", "mailto:")):
                continue
            if v.startswith("#"):
                assert v == "#" or v[1:] in ids, f"{tag} {attr}={v}"
            else:
                assert (SITE / v).is_file(), v


def test_B1_scripts_are_files_and_outside_hosts_are_few():
    p = page()
    for tag, a in p.tags:
        if tag == "script":
            assert a.get("src", "").startswith("assets/"), "no inline or outside scripts"
    hosts = set(re.findall(r"https://([a-z0-9.-]+)", all_text()))
    assert hosts <= {"fonts.googleapis.com", "fonts.gstatic.com", "github.com", "www.w3.org"}, hosts


def test_B1_the_founder_profile_has_no_phone_number():
    # The CV's phone number stays off a public page; email, GitHub and city are enough.
    text = all_text()
    assert not re.search(r"\+?970[\s-]*5\d", text)
    assert "595 457" not in text
    assert "mailto:AmjadKhaliliah1998@gmail.com" in text
    assert "https://github.com/abuwalid1998" in text


def test_B1_every_folder_the_site_names_is_in_the_repository():
    folders = [a["data-folder"] for _, a in page().tags if "data-folder" in a]
    assert len(folders) >= 15
    for f in folders:
        assert (ROOT / f).exists(), f


def test_B1_every_design_stop_follows_nodes_the_diagram_draws():
    p = page()
    nodes = {a["data-id"] for t, a in p.tags if t == "g" and "node" in a.get("class", "").split()}
    stops = [a for t, a in p.tags if t == "li" and "data-route" in a]
    assert len(stops) >= 12
    for s in stops:
        for n in s["data-route"].split(">"):
            assert n in nodes, (s["data-route"], n)
    # The payment starts at the till and ends there.
    assert stops[0]["data-route"].split(">")[0] == "till"
    assert stops[-1]["data-route"].split(">")[-1] == "till"


def test_B1_the_state_machine_walks_only_allowed_transitions():
    # docs/design/solution-design.md 4.5: the allowed transitions.
    allowed = {
        "CREATED": {"AUTHORISED", "HELD", "DECLINED", "EXPIRED", "CANCELLED"},
        "HELD": {"AUTHORISED", "DECLINED"}, "AUTHORISED": {"SUBMITTED"},
        "SUBMITTED": {"SENT", "DECLINED", "SUBMITTED"}, "SENT": {"CREDITED", "REJECTED", "UNKNOWN"},
        "UNKNOWN": {"CREDITED", "REJECTED", "UNKNOWN"}, "CREDITED": {"FINAL", "REFUNDED"},
        "FINAL": {"REFUNDED"}, "REJECTED": {"SUBMITTED"},
    }
    p = page()
    states = {a["data-id"] for t, a in p.tags if t == "g" and "state" in a.get("class", "").split()}
    assert states == set(allowed) | {"DECLINED", "EXPIRED", "CANCELLED", "REFUNDED"}
    walk = [a["data-state-route"] for t, a in p.tags if t == "li" and "data-state-route" in a]
    assert walk[0] == "CREATED"
    for step in walk[1:]:
        a, b = step.split(">")
        assert b in allowed[a], step


def test_B1_the_decision_count_is_the_repositorys():
    adrs = len([f for f in (ROOT / "docs" / "adr").glob("[0-9][0-9][0-9][0-9]-*.md") if not f.name.startswith("0000")])
    counts = {a.get("data-fact"): a.get("data-count") for _, a in page().tags if "data-fact" in a}
    assert counts["adrs"] == str(adrs)
    assert counts["stages"] == "26"


def test_B1_reduced_motion_is_honoured():
    css = (SITE / "assets" / "site.css").read_text(encoding="utf-8")
    js = (SITE / "assets" / "site.js").read_text(encoding="utf-8")
    assert "prefers-reduced-motion: reduce" in css
    assert "prefers-reduced-motion: reduce" in js


def test_B1_the_site_works_in_a_browser():
    node = shutil.which("node")
    if not node:
        pytest.skip("node not installed")
    probe = subprocess.run([node, "-e", "require('playwright')"], capture_output=True, text=True)
    if probe.returncode != 0:
        pytest.skip("Playwright not installed for node")
    r = subprocess.run([node, str(ROOT / "tests" / "site" / "smoke.mjs")], capture_output=True, text=True, timeout=300)
    assert r.returncode == 0, r.stdout + r.stderr
