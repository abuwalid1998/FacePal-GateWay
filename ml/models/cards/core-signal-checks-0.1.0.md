# Model card: FaceReader core signal checks 0.1.0

## Summary
- Step: pulse (rPPG), replay and injection checks, match score calibration and the decision
- Code: `sdk/facereader-core/core/src/` (`rppg.cpp`, `liveness.cpp`, `matcher.cpp`, `pipeline.cpp`)
- Owner: ML lead. Written 2026-12-10, stage R.

These are signal-processing checks, not learned models. They have a card because they produce
scores that go into the liveness evidence record. The server judges those scores against each
bank's thresholds.

## Intended use
- **Pulse score (`rppg`).** It measures how strong a heartbeat-like colour change is in the
  skin of the forehead and cheeks. It uses the plane-orthogonal-to-skin method on the mean skin
  colour of each frame, at 0.7 to 4 Hz. The score is the signal-to-noise ratio of the strongest
  peak and its harmonic, mapped through a logistic. The heart rate itself is never output.
- **Replay score.** A "pulse" that also shows up outside the face is likely a screen or a
  lighting change. The score is the correlation between the face signal and the background
  signal.
- **Injection flags.**
  - The platform reports a camera that is not physical.
  - Frame times run backwards.
  - Frame intervals are perfectly regular (under 0.01% variation).
  - More than 20% of consecutive frames are identical.
- Not for: identifying people, estimating health or heart rate, or any use off the phone.

## Origin and licence
- The pulse method is from Wang, den Brinker, Stuijk and de Haan, "Algorithmic principles of
  remote PPG", IEEE TBME 2017. It is a published algorithm with no weights, and was implemented
  from the paper. Legal still has to run a patent search.
- No training data. The defaults are starting values, to be tuned by the ML lead on the
  consented lab collection only. Customer data is never used.

## Evaluation
- Unit tests on synthetic signals (`core/tests`):
  - A 72 bpm pulse under noise and slow light drift is found, and scores high.
  - Noise alone scores low.
  - The same signal on the face and the background reads as a replay.
- Not yet evaluated on people. The `ml/eval` report on the lab collection is attached here when
  it exists, with every group shown separately.
- **Known gap by skin tone.** rPPG signal strength falls on darker skin in published studies. The
  skin tone rows of the evaluation must be read before any threshold is set.

## Limits and known failures
- The pulse score over a 1.2 s capture is weak. That is about 1.5 heartbeats, and the frequency
  resolution is coarse. It is one signal among several, never a decision on its own.
- Strong head motion, flickering light and low light all lower the score. Too many of them makes
  the check fail closed (`NOT_LIVE`), never pass.
- A high-quality deepfake replayed on a screen can carry a pulse. The replay and deepfake checks
  are there for that case.

## Review
ML lead, security lead, and the external liveness lab before stage X. Not yet reviewed.
