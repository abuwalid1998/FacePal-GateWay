# Chaos experiments (stage W, W.2): work in progress

LitmusChaos `ChaosEngine` drafts for the four failures stage W must survive: pod loss, node
loss, cell loss and site loss (ADR-0051). Not yet usable:

- The probes read `facepal_payments_in_state{state="UNKNOWN"}`, which the transaction engine
  does not publish yet.
- The Argo CD application, the `chaos` project, the Litmus charts and the manifest tests come
  with the rest of stage W part 3.
