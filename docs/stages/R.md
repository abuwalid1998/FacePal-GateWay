# Stage R: FaceReader (own track)

Status: Not started

Goal: A face, pulse and deepfake check that runs on the phone in about 1.5 seconds

Depends on: B; plugs into P

Build: C++ core with Kotlin and Swift bindings; face detection and landmarks; embedding and matcher; rPPG pulse model; deepfake, replay and injection detectors; template encryption with a hardware key; evaluation harness with labelled test sets split by age, skin tone and head covering; attack test kit (photos, screens, masks, deepfake videos); signed model packages

Tasks:

- [ ] R.1 Evaluation harness in ml/eval with per-group reporting
- [ ] R.2 C++17 core implementing sdk/facereader-core/api
- [ ] R.3 Detection, landmarks, embedding, matcher
- [ ] R.4 rPPG, deepfake, replay and injection detectors
- [ ] R.5 Template encryption with a hardware key
- [ ] R.6 Attack test kit, signed model packages, model cards

Agent prompt:

```text
Read docs/design/ section 4.6 and docs/stages/R.md. Build sdk/facereader-core in C++17 implementing the interface in sdk/facereader-core/api. Start with licensed pretrained models listed in ml/models/LICENSES.md; never train on customer data. Write the evaluation harness in ml/eval first, then improve models until the targets in the card pass. Report every metric per group.
```

Done when:

- [ ] First-look success at least 97% and false match no higher than 1 in 100,000 on the test set
- [ ] attack kit fully caught
- [ ] median check under 1.5 seconds on the reference mid-range phone
- [ ] model cards written

Human review: ML lead, security lead, an external liveness lab before stage X

Notes from the plan:

The FaceReader is the highest-risk stage. The agent can build the pipeline, harness and bindings quickly, but model quality, attack resistance and fairness need ML experts and an independent lab.

What was built and what changed from the plan:

_Filled in when the stage is done._
