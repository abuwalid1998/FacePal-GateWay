# Liveness lab test of the FaceReader (stage X.2)

Owner: ml-lead, with the security lead. An accredited lab tests the FaceReader's presentation
attack detection against ISO/IEC 30107-3 on the reference phones. Its report goes into
[PMA-16](../pma-pack/PMA-16-liveness-lab-test.md). Nothing here is a result.

## What the lab receives

- The sample apps built from `sdk/android` and `sdk/ios` with the signed model package the
  release will ship (`sdk/facereader-core`, ADR-0022), on the reference devices of
  `ml/eval/targets.yaml`.
- The attack kit (`ml/attack-kit/kit.yaml`): the species below, which the lab extends with its
  own.
- The evaluation harness (`ml/eval/`) so the lab can report in the same groups the release gates
  use (age band, skin tone, head covering).

## Attack species and minimum presentations

The minimum per species comes from the kit; the lab may present more.

| Species | Minimum presentations | Kind |
|---------|-----------------------|------|
| `print_photo` | 200 | presentation |
| `print_cutout` | 100 | presentation |
| `screen_replay` | 200 | presentation |
| `paper_mask` | 100 | presentation |
| `silicone_mask` | 50 | presentation |
| `deepfake_video` | 200 | presentation |
| `virtual_camera` | 100 | injection |
| `frame_injection` | 100 | injection |

## Metrics the report must give

APCER per species and attack potential level, BPCER over bona fide presentations per group, and
the attack presentation non-response rate, each with its 95% confidence bound, as ISO/IEC
30107-3 defines them. Injection species are tested through the capture path, not in front of
the lens.

## Pass criteria

Every presentation of every species refused (the kit's "fully caught"), and BPCER within the
first-look target of `ml/eval/targets.yaml` for every group. TODO(ml-lead): agree the
criteria with the lab and record its accreditation.
