# ADR-0091: The ml zone is under the admission policies, and a pod fetches its own model

Date: 2026-12-22. Status: accepted. Stages F and S. Amends ADR-0054 and ADR-0023.

## Context

The `ml` namespace runs the risk models, and no zone policy named it: no default deny, no signature or
registry check, no workload identity check. Adding the zone alone would have stopped the models:

- KServe adds its own container to download the model. Its image is unsigned and set by tag.
- Default deny blocks the model bucket.

Two more gaps showed up. The SHA-256 in the rollout file, which the fraud lead approves, was only an
annotation, so nobody compared it with the model being served. And `require-workload-identity` was
tested but missing from the kustomization, so no cluster would have had it.

## Options

1. Rebuild and sign KServe's downloader, and point KServe at it. KServe is not installed by this
   repository, and the checksum would still go unchecked.
2. Except KServe's image from the policies. Any pod in the zone could then use the exception.
3. Download the model in an init container that runs the model server's own signed image.

## Decision

- Option 3. `facepal_risk fetch` reads the two files from S3 and compares `model.txt` with the
  reviewed SHA-256 before it writes anything. The pod no longer sets `STORAGE_URI`, which is what
  makes KServe add its downloader.
- Default deny, signed images and images by digest now cover `ml`. In place of the list of service
  names, every pod in `ml` must mount the SPIFFE driver and run behind the workload proxy.
- Model pods may reach DNS and port 443 on public addresses. S3 has no fixed addresses to name.
- `require-workload-identity` is in the kustomization. A test compares the folder with that list.

## Consequences

- A changed or missing model keeps the new pod from starting. Running pods go on, and without any
  model the risk engine scores with rules only.
- The policies refuse other pods in `ml`, such as training jobs or an unproxied Feast.
- `metadata.json` has no checksum of its own: it must only name the same model.
- On its first sync a cluster starts enforcing workload identity in the cells, edge and PCI zones too.
  The policy tests pass every service's chart.
- Checked with Kyverno's command line on the pods KServe would make. The signature check needs a
  registry, and nothing here has run on a cluster.
