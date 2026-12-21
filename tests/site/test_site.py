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
    allowed = {"fonts.googleapis.com", "fonts.gstatic.com", "github.com", "www.w3.org",
               "formsubmit.co", "abuwalid1998.github.io"}  # ADR-0067: the apply form's delivery
    assert hosts <= allowed, hosts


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


def test_B1_the_logo_is_the_documents_smiling_mark_everywhere():
    # ADR-0066: the mark from the solution design document, drawn once and reused.
    text = (SITE / "index.html").read_text(encoding="utf-8")
    marks = re.findall(r'<svg class="logo-mark[^"]*" viewBox="0 0 64 64"[^>]*>(.*?)</svg>', text, re.S)
    assert len(marks) >= 3, "bar, hero and footer"
    for m in marks:
        assert 'class="logo-box"' in m and m.count('class="logo-eye"') == 2 and 'class="logo-smile"' in m
    favicon = (SITE / "assets" / "favicon.svg").read_text(encoding="utf-8")
    assert "M20 38q12 12 24 0" in favicon


def test_B1_every_document_the_docs_section_links_is_in_the_repository():
    docs = [(a["data-doc"], a["href"]) for t, a in page().tags if t == "a" and "data-doc" in a]
    assert len(docs) >= 10
    for path, href in docs:
        assert (ROOT / path).exists(), path
        kind = "tree" if (ROOT / path).is_dir() else "blob"
        assert href == f"https://github.com/abuwalid1998/FacePal-GateWay/{kind}/HEAD/{path}", href


def test_B1_the_plans_are_the_billing_fee_plans():
    plans = dict(re.findall(r'^  (\w+): \{ rate_percent: "([0-9.]+)" \}', (ROOT / "platform" / "billing" / "fee-plans.yaml").read_text(encoding="utf-8"), re.M))
    p = page()
    cards = {a["data-plan"]: a["data-rate"] for t, a in p.tags if t == "li" and "data-plan" in a}
    assert cards == plans
    options = [a["value"] for t, a in p.tags if t == "option" and re.fullmatch(r"[0-9]\.[0-9]{2}", a.get("value", ""))]
    assert sorted(options) == sorted(plans.values())
    # The calculator starts from the pilot bank's revenue share.
    share = re.search(r'revenue_share_percent: "([0-9.]+)"', (ROOT / "tenants" / "sbka.yaml").read_text(encoding="utf-8")).group(1)
    inputs = {a.get("name"): a.get("value") for t, a in p.tags if t == "input"}
    assert inputs["share"] == share


def test_B1_every_application_is_emailed_to_the_founder():
    # ADR-0067: FormSubmit emails each application, every field in a table, to the founder.
    p = page()
    forms = [a for t, a in p.tags if t == "form"]
    apply = [a for a in forms if "apply-form" in a.get("class", "")]
    assert len(apply) == 1
    # FormSubmit's alias for amjadkhaliliah1998@gmail.com, from its activation email.
    assert apply[0]["action"] == "https://formsubmit.co/c4ae08260362d69ae877e8f5db4a0e93"
    assert apply[0]["data-fallback"] == "amjadkhaliliah1998@gmail.com"
    assert apply[0]["method"] == "post"
    hidden = {a["name"]: a.get("value") for t, a in p.tags if t == "input" and a.get("type") == "hidden"}
    assert hidden["_template"] == "table"
    assert hidden["_next"].startswith("https://abuwalid1998.github.io/FacePal-GateWay/")
    names = {a.get("name") for t, a in p.tags if t in ("input", "select", "textarea")}
    assert {"role", "organisation", "name", "email", "place", "volume", "message", "_honey"} <= names
    # FormSubmit activates per sending address: every browser must send only the origin.
    metas = {a.get("name"): a.get("content") for t, a in p.tags if t == "meta"}
    assert metas["referrer"] == "strict-origin"
    assert 'referrerPolicy: "strict-origin"' in (SITE / "assets" / "site.js").read_text(encoding="utf-8")
    # No other form sends anything anywhere.
    for a in forms:
        if a is not apply[0]:
            assert not a.get("action", "").startswith(("http:", "https:", "//")), a


def test_B1_the_founder_section_is_a_brief_not_a_cv():
    # ADR-0068: a short introduction, no career figures, timeline, skills or certificates.
    text = (SITE / "index.html").read_text(encoding="utf-8")
    founder = re.search(r'<section class="founder" id="founder">(.*?)</section>', text, re.S).group(1)
    for cv in ("kpis", "timeline", "skills", "certs", "projects", "data-count"):
        assert cv not in founder, cv
    words = len(re.sub(r"<[^>]+>", " ", founder).split())
    assert words <= 150, words
    assert "mailto:AmjadKhaliliah1998@gmail.com" in founder


def test_B1_the_background_answers_the_pointer_only_under_motion():
    css = (SITE / "assets" / "site.css").read_text(encoding="utf-8")
    js = (SITE / "assets" / "site.js").read_text(encoding="utf-8")
    assert '<canvas class="field" aria-hidden="true">' in (SITE / "index.html").read_text(encoding="utf-8")
    assert ".field {" in css and "display: none" in css.split(".field {")[1].split("}")[0]
    assert ".motion .field { display: block; }" in css
    assert "if (!canvas || !motion) return;" in js
    assert "document.hidden" in js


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
