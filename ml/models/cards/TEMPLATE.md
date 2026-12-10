# Model card: <name> <version>

Copy this file to `ml/models/cards/<name>-<version>.md` for every model in a signed package.
The package manifest names the card; a package without a card is not signed (`ml/packaging`).

## Summary
- Step: detection | landmarks | embedding | pad | deepfake
- Version, file name in the package and SHA-256 (from the manifest)
- Owner (ML lead) and date

## Intended use
What it decides inside FaceReader and what it must not be used for (identification, emotion,
age or ethnicity inference, any use off the phone).

## Origin and licence
- Source and licence (row in `ml/models/LICENSES.md`)
- Training data: name, licence, consent basis. **No customer data.**
- Changes we made (quantisation, fine-tuning) and on what data

## Evaluation
The latest `ml/eval` report for the package this model ships in, attached unchanged:
- Overall: first-look success, false match rate at the operating threshold, attack kit result, median duration
- **Every group**: age band, skin tone, head covering, with the sample sizes
- Groups with too little data, and what is being done to get more

## Limits and known failures
Lighting, pose, occlusion, eyewear, head coverings, devices; attacks known to get closer than
others.

## Review
ML lead, security lead, and (before stage X) the external liveness lab, with dates.
