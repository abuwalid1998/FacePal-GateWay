"""Stage X.1: docs/approvals/pma-pack/ has one file per PMA requirement, each linking to evidence
that exists, and every gap is a TODO with an owner (pip install pytest)."""

import re
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
PACK = ROOT / "docs/approvals/pma-pack"
OWNERS = {"founder", "solution-architect", "security-lead", "legal-counsel", "platform-lead",
          "ml-lead", "head-of-payments-operations", "product-owner", "finance-lead", "fraud-lead"}
STATUSES = {"Met in the repository", "Partly met", "Gap"}
SECTIONS = ["## Requirement", "## How FacePal meets it", "## Evidence", "## Gaps"]
LINK = re.compile(r"\]\(([^)#\s]+)(#[^)]*)?\)")
TODO = re.compile(r"TODO\(([^)]*)\)")


def requirements():
    return sorted(p for p in PACK.glob("PMA-*.md"))


def test_X1_the_pack_has_a_file_per_requirement_and_an_index_of_them():
    files = requirements()
    assert len(files) >= 12
    index = (PACK / "README.md").read_text(encoding="utf-8")
    for f in files:
        assert f"]({f.name})" in index, f"README.md does not list {f.name}"
    ids = [f.name.split("-")[1] for f in files]
    assert ids == sorted(ids) and len(set(ids)) == len(ids)


@pytest.mark.parametrize("path", requirements(), ids=lambda p: p.name)
def test_X1_each_requirement_states_its_source_owner_status_and_sections(path):
    text = path.read_text(encoding="utf-8")
    assert text.startswith(f"# {path.stem.split('-', 2)[0]}-{path.stem.split('-', 2)[1]}: ")
    assert re.search(r"^Source: .+", text, re.M), "no Source line"
    owner = re.search(r"^Owner: (\S+)$", text, re.M)
    assert owner and owner[1] in OWNERS, "Owner must be one of the roles"
    status = re.search(r"^Status: (.+)$", text, re.M)
    assert status and status[1] in STATUSES
    positions = [text.find(s) for s in SECTIONS]
    assert -1 not in positions and positions == sorted(positions), "sections missing or out of order"
    todos = TODO.findall(text)
    if status[1] == "Met in the repository":
        assert not todos, "a requirement met in the repository has no open TODO"
    else:
        assert todos, "a gap names what is missing as TODO(owner)"
    evidence = text[text.find("## Evidence"):text.find("## Gaps")]
    assert LINK.search(evidence) or status[1] == "Gap", "no evidence linked"


@pytest.mark.parametrize("path", sorted(PACK.glob("*.md")), ids=lambda p: p.name)
def test_X1_every_link_resolves_and_every_todo_has_an_owner(path):
    text = path.read_text(encoding="utf-8")
    for target, _ in LINK.findall(text):
        if target.startswith(("http://", "https://", "mailto:")):
            continue
        assert (path.parent / target).resolve().exists(), f"{path.name}: {target} does not exist"
    for owner in TODO.findall(text):
        assert owner in OWNERS, f"{path.name}: TODO({owner}) names no known owner"
    assert "TODO " not in text and "TODO:" not in text, "every TODO names its owner: TODO(role)"


def test_X1_no_test_result_is_claimed_that_the_repository_does_not_hold():
    # Outside results (PMA approval, CCM report, penetration test, lab) are never written as done.
    for f in requirements():
        text = f.read_text(encoding="utf-8").lower()
        for claim in ("pma approved", "approval received", "passed the penetration test", "lab certified"):
            assert claim not in text, f"{f.name} claims '{claim}'"
