{{- /*
One model's predictor (ADR-0054). KServe RawDeployment makes it a Deployment and a Service whose
port 80 goes to the first container's first port, so the workload proxy is first: it serves
mutual TLS with the pod's SVID (risk-model in ml), answers only what contracts/callers.yaml
names, and passes to the model server on the pod's loopback. The model binds 127.0.0.1 only.
*/ -}}
{{- define "risk-model.predictor" -}}
{{- $root := index . 0 -}}
{{- $m := index . 1 -}}
{{- $min := index . 2 -}}
{{- $percent := index . 3 -}}
{{- $tls := $root.Values.workloadTLS -}}
minReplicas: {{ $min }}
maxReplicas: {{ $root.Values.maxReplicas }}
serviceAccountName: {{ $root.Values.serviceAccountName }}
# A native sidecar: it starts first and the proxy starts once the SVID is written (ADR-0052).
initContainers:
  - name: spiffe-helper
    image: "{{ required "workloadTLS.helper.image.repository is required" $tls.helper.image.repository }}@{{ required "workloadTLS.helper.image.digest is required" $tls.helper.image.digest }}"
    restartPolicy: Always
    args: ["-config", "/etc/spiffe-helper/helper.conf"]
    ports:
      - { name: svid-health, containerPort: {{ $tls.helper.healthPort }} }
    startupProbe:
      httpGet: { path: /ready, port: svid-health }
      periodSeconds: 1
      failureThreshold: 120
    livenessProbe:
      httpGet: { path: /live, port: svid-health }
      periodSeconds: 10
    resources: {{- toYaml $tls.helper.resources | nindent 6 }}
    securityContext:
      runAsUser: 65532          # the proxy's distroless nonroot user, so the key (0600) is its own
      runAsGroup: 65532
      allowPrivilegeEscalation: false
      readOnlyRootFilesystem: true
      capabilities: { drop: [ALL] }
    volumeMounts:
      - { name: spiffe-workload-api, mountPath: /spiffe-workload-api, readOnly: true }
      - { name: spiffe-helper-config, mountPath: /etc/spiffe-helper, readOnly: true }
      - { name: svid, mountPath: {{ $tls.dir }} }
  # The model comes with our own signed image and is checked against the reviewed sha256. A
  # STORAGE_URI variable would make KServe add its own, unsigned downloader (ADR-0091).
  - name: fetch-model
    image: "{{ $root.Values.image.repository }}@{{ $root.Values.image.digest }}"
    args: ["fetch", "--uri", {{ required "a model entry needs storage_uri" $m.storage_uri | quote }}, "--sha256", {{ required "a model entry needs sha256" $m.sha256 | quote }}, "--out", "/mnt/models"]
    resources:
      requests: { cpu: 100m, memory: 128Mi }
      limits: { memory: 512Mi }
    securityContext:
      runAsNonRoot: true
      runAsUser: 10001
      allowPrivilegeEscalation: false
      readOnlyRootFilesystem: true
      capabilities: { drop: [ALL] }
    volumeMounts:
      - { name: model, mountPath: /mnt/models }
containers:
  - name: workload-proxy
    image: "{{ required "workloadTLS.proxy.image.repository is required" $tls.proxy.image.repository }}@{{ required "workloadTLS.proxy.image.digest is required" $tls.proxy.image.digest }}"
    ports:
      - { name: https, containerPort: 8443, protocol: TCP }
      - { name: management, containerPort: 8081, protocol: TCP }
    env:
      - { name: WORKLOAD_TLS_DIR, value: {{ $tls.dir | quote }} }
      - { name: UPSTREAM_URL, value: "http://127.0.0.1:8080" }
      - { name: UPSTREAM_READY_PATH, value: /v2/health/ready }
    readinessProbe:
      httpGet: { path: /readyz, port: management }
      periodSeconds: 5
    livenessProbe:
      httpGet: { path: /healthz, port: management }
      periodSeconds: 10
    resources: {{- toYaml $tls.proxy.resources | nindent 6 }}
    securityContext:
      runAsNonRoot: true
      runAsUser: 65532
      runAsGroup: 65532
      allowPrivilegeEscalation: false
      readOnlyRootFilesystem: true
      capabilities: { drop: [ALL] }
    volumeMounts:
      - { name: svid, mountPath: {{ $tls.dir }}, readOnly: true }
  - name: kserve-container
    image: "{{ $root.Values.image.repository }}@{{ $root.Values.image.digest }}"
    args: ["serve", "--model", "/mnt/models", "--port", "8080", "--host", "127.0.0.1"
      {{- with $percent }}, "--traffic-percent", "{{ . }}"{{ end }}]
    resources: {{- toYaml $root.Values.resources | nindent 6 }}
    securityContext:
      runAsNonRoot: true
      runAsUser: 10001
      allowPrivilegeEscalation: false
      readOnlyRootFilesystem: true
      capabilities: { drop: [ALL] }
    volumeMounts:
      - { name: model, mountPath: /mnt/models, readOnly: true }
volumes:
  - { name: model, emptyDir: { sizeLimit: 256Mi } }
  - { name: spiffe-workload-api, csi: { driver: csi.spiffe.io, readOnly: true } }
  - { name: spiffe-helper-config, configMap: { name: risk-model-spiffe-helper } }
  - { name: svid, emptyDir: { medium: Memory, sizeLimit: 1Mi } }
{{- end -}}

{{- define "risk-model.annotations" -}}
facepal.example/model-version: {{ required "a model entry needs version" .version | quote }}
facepal.example/registry-version: {{ .registry_version | quote }}
facepal.example/model-sha256: {{ required "a model entry needs sha256" .sha256 | quote }}
serving.kserve.io/deploymentMode: RawDeployment
{{- end -}}

{{- define "risk-model.isvc" -}}
{{- $root := index . 0 -}}
{{- $name := index . 1 -}}
{{- $m := index . 2 -}}
{{- $min := index . 3 -}}
{{- $percent := index . 4 -}}
apiVersion: serving.kserve.io/v1beta1
kind: InferenceService
metadata:
  name: {{ $name }}
  namespace: {{ $root.Values.namespace }}
  labels:
    app.kubernetes.io/name: {{ $name }}
    app.kubernetes.io/part-of: facepal
  annotations:
    {{- include "risk-model.annotations" $m | nindent 4 }}
spec:
  predictor:
    {{- include "risk-model.predictor" (list $root $m $min $percent) | nindent 4 }}
{{- end -}}
