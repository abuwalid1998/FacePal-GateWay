# ml/eval: FaceReader evaluation harness (stage R.1)

This harness takes the trial records of one FaceReader run on a labelled test set. It returns a
report with every metric shown overall, per group and per attack species. It also gives a verdict
against the release targets in `targets.yaml`.

```bash
cd ml/eval
python3 -m pip install -r requirements.txt
python3 -m pytest -q
python3 -m facepal_eval --trials <trials.jsonl> --out <report dir>
```

The exit status gives the verdict:

| Exit | Verdict |
|---|---|
| 0 | PASS |
| 1 | FAIL |
| 2 | INSUFFICIENT_DATA |
| 3 | NOT_EVIDENCE (synthetic data) |
| 4 | bad input |

## Rules the harness enforces
- **Bounds, not estimates.** A gate passes only when its 95% one-sided bound clears the target.
  For example, a false match rate of 1 in 100,000 needs at least 299,572 impostor comparisons
  with no false match.
- **Every group is reported.** Each value of age band, skin tone and head covering gets a row,
  even with no data. A group with fewer than 300 attempts cannot pass its own first-look gate.
  The gap between the best and worst group must stay within 2 percentage points.
- **The whole attack kit.** Every species in `ml/attack-kit/kit.yaml` must be fully refused, with
  at least its minimum number of presentations.
- **No customer data.** A dataset that declares customer data is refused.
- **Scores and bands only.** An unknown field in a record is refused, so an image, an embedding
  or a name cannot travel with the results.
- **Synthetic data is never evidence.** Synthetic sets exist only to test this harness, and their
  verdict is always NOT_EVIDENCE.

The record format is described at the top of `facepal_eval/trials.py`.
