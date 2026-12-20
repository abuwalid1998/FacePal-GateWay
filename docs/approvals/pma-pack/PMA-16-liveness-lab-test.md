# PMA-16: Liveness lab test of the FaceReader

Source: [techstack.md](../../../docs/design/techstack.md), security controls ("Testing" and "Monitoring and response"); confirm against the instruction text
Owner: ml-lead
Status: Partly met

## Requirement

The FaceReader's presentation attack detection is tested by an independent lab against ISO/IEC
30107-3.

## How FacePal meets it

The evaluation harness measures the FaceReader per group against the targets in its card, and
the attack kit exercises presentation attacks; models are licensed and never trained on customer
data. The lab test is planned in the liveness-lab plan.

## Evidence

- [ml/eval/README.md](../../../ml/eval/README.md): the evaluation harness
- [ml/eval/targets.yaml](../../../ml/eval/targets.yaml): the targets
- [docs/adr/0022-facereader-core-models-and-evaluation.md](../../../docs/adr/0022-facereader-core-models-and-evaluation.md): models and evaluation
- [docs/approvals/liveness-lab/test-plan.md](../../../docs/approvals/liveness-lab/test-plan.md): the plan for the lab

## Gaps

- TODO(ml-lead): choose the accredited lab, run the test and attach its report with APCER and
  BPCER per attack type.
