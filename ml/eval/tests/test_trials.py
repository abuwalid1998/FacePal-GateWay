import json

import pytest

from facepal_eval.trials import TrialError, load

HEADER = {
    "kind": "dataset",
    "name": "lab-2027-01",
    "source": "consented_collection",
    "licence": "FacePal collection consent v1",
    "customer_data": False,
}
GROUPS = {"age_band": "30-44", "skin_tone": "monk_4_6", "head_covering": "hijab"}


def write(tmp_path, rows):
    path = tmp_path / "trials.jsonl"
    path.write_text("\n".join(json.dumps(r) for r in rows) + "\n", encoding="utf-8")
    return path


def test_loads_every_kind(tmp_path):
    rows = [
        HEADER,
        {"kind": "comparison", "pair": "genuine", "score": 0.97, "groups": GROUPS},
        {"kind": "comparison", "pair": "impostor", "score": 0.12, "groups": GROUPS},
        {"kind": "attempt", "subject": "s0001", "first_look": True, "passed": True, "attempts": 1,
         "duration_ms": 1310, "device": "ref-mid", "groups": GROUPS},
        {"kind": "attack", "species": "print_photo", "instrument": "a4-matte", "passed": False, "groups": GROUPS},
    ]
    data = load(write(tmp_path, rows))
    assert data.dataset.name == "lab-2027-01"
    assert len(data.comparisons) == 2 and len(data.attempts) == 1 and len(data.attacks) == 1
    assert data.comparisons[0].genuine and not data.comparisons[1].genuine


def test_customer_data_is_refused(tmp_path):
    with pytest.raises(TrialError, match="customer data"):
        load(write(tmp_path, [dict(HEADER, customer_data=True)]))


def test_a_file_without_a_dataset_header_is_refused(tmp_path):
    with pytest.raises(TrialError, match="dataset"):
        load(write(tmp_path, [{"kind": "comparison", "pair": "genuine", "score": 0.9, "groups": GROUPS}]))


@pytest.mark.parametrize("field", ["image", "embedding", "name", "template"])
def test_unknown_fields_are_refused_so_no_image_or_name_slips_in(tmp_path, field):
    row = {"kind": "comparison", "pair": "genuine", "score": 0.9, "groups": GROUPS, field: "x"}
    with pytest.raises(TrialError, match=f"line 2.*{field}"):
        load(write(tmp_path, [HEADER, row]))


def test_scores_must_be_probabilities(tmp_path):
    with pytest.raises(TrialError, match="score"):
        load(write(tmp_path, [HEADER, {"kind": "comparison", "pair": "genuine", "score": 1.2, "groups": GROUPS}]))


def test_group_values_must_be_listed(tmp_path):
    groups = dict(GROUPS, skin_tone="pale")
    with pytest.raises(TrialError, match="skin_tone"):
        load(write(tmp_path, [HEADER, {"kind": "comparison", "pair": "genuine", "score": 0.9, "groups": groups}]))
