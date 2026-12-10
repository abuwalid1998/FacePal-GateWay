import dataclasses

import pytest

from facepal_eval import gates, synthetic
from facepal_eval.gates import Status
from facepal_eval.targets import load_kit, load_targets

TARGETS = load_targets()
KIT = load_kit(TARGETS)


def lab(**kw):
    """A labelled set that meets every target, marked as lab data so the verdict can pass."""
    data = synthetic.generate(seed=7, **kw)
    return dataclasses.replace(data, dataset=dataclasses.replace(data.dataset, source="consented_collection"))


@pytest.fixture(scope="module")
def good():
    return lab()


def status(report, name, scope="all"):
    return next(g for g in report.gates if g.name == name and g.scope == scope).status


def test_a_set_that_meets_every_target_passes(good):
    report = gates.evaluate(good, TARGETS, KIT)
    failing = [g for g in report.gates if g.status not in (Status.PASS, Status.INFO)]
    assert failing == []
    assert report.verdict is Status.PASS


def test_one_attack_that_gets_through_fails_the_kit(good):
    bad = synthetic.let_attack_through(good, "screen_replay")
    report = gates.evaluate(bad, TARGETS, KIT)
    assert status(report, "attack_kit", "species=screen_replay") is Status.FAIL
    assert status(report, "attack_kit", "species=print_photo") is Status.PASS
    assert report.verdict is Status.FAIL


def test_a_species_with_too_few_presentations_is_not_evidence():
    report = gates.evaluate(lab(attacks_per_species=3), TARGETS, KIT)
    assert status(report, "attack_kit", "species=silicone_mask") is Status.INSUFFICIENT_DATA


def test_no_false_match_in_too_few_comparisons_is_not_yet_one_in_100000():
    report = gates.evaluate(lab(impostors=50_000), TARGETS, KIT)
    assert status(report, "false_match_rate") is Status.INSUFFICIENT_DATA
    assert report.verdict is Status.INSUFFICIENT_DATA


def test_false_matches_fail():
    report = gates.evaluate(lab(impostors=300_000, false_matches=10), TARGETS, KIT)
    assert status(report, "false_match_rate") is Status.FAIL


def test_a_group_that_is_served_worse_fails_its_own_gate_and_the_gap(good):
    worse = synthetic.fail_first_looks(good, "skin_tone", "monk_7_10", rate=0.08)
    report = gates.evaluate(worse, TARGETS, KIT)
    assert status(report, "first_look_success", "skin_tone=monk_7_10") is Status.FAIL
    assert status(report, "first_look_success", "skin_tone=monk_1_3") is Status.PASS
    assert status(report, "first_look_gap", "skin_tone") is Status.FAIL


def test_slow_checks_on_the_reference_phone_fail():
    report = gates.evaluate(lab(duration_ms=1700), TARGETS, KIT)
    assert status(report, "median_duration_ms", "device=ref-mid") is Status.FAIL


def test_synthetic_data_is_never_evidence():
    report = gates.evaluate(synthetic.generate(seed=7), TARGETS, KIT)
    assert report.verdict is Status.NOT_EVIDENCE
