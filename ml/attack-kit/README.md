# Attack test kit (stage R.6)

`kit.yaml` lists the attack species FaceReader must refuse, and the minimum number of
presentations of each that a test set needs. The evaluation harness (`ml/eval`) reads it. The
attack kit gate passes only when every presentation of every species was refused.

## How presentations are collected
- **Who.** Paid actors who consent in writing, with the same consent form as the lab collection.
  Never customers, never photos found online.
- **What is recorded.** Each presentation produces one trial record:
  `{"kind": "attack", "species": ..., "instrument": ..., "passed": ...}`. The record says only
  whether the attack got through, never the scores. Videos of the attacks stay in the lab's
  storage and are deleted under the collection's retention rule.
- **How it is run.** Every species is tried on the reference phone and on the low-end phone.
  - Presentation attacks are held in front of the camera.
  - Injection attacks go through the capture path: a virtual camera driver, or hooked frame
    callbacks on a rooted test device.
- **How the kit grows.** The external liveness lab adds its own species before stage X. Any new
  attack seen in the field is added here, and the kit is run again before the next model package
  is signed.

## Gate
`python -m facepal_eval --trials <lab trials> --out <dir>`, run from `ml/eval`. Each
`attack_kit species=<id>` row must say PASS.
