{{- define "risk-model.predictor" -}}
{{- $root := index . 0 -}}
{{- $m := index . 1 -}}
{{- $min := index . 2 -}}
minReplicas: {{ $min }}
maxReplicas: {{ $root.Values.maxReplicas }}
serviceAccountName: {{ $root.Values.serviceAccountName }}
containers:
  - name: kserve-container
    image: "{{ $root.Values.image.repository }}@{{ $root.Values.image.digest }}"
    args: ["serve", "--model", "/mnt/models", "--port", "8080"]
    ports: [{ containerPort: 8080, protocol: TCP }]
    env:
      - name: STORAGE_URI
        value: {{ required "a model entry needs storage_uri" $m.storage_uri | quote }}
    readinessProbe:
      httpGet: { path: /v2/health/ready, port: 8080 }
    resources: {{- toYaml $root.Values.resources | nindent 6 }}
    securityContext:
      runAsNonRoot: true
      runAsUser: 10001
      allowPrivilegeEscalation: false
      readOnlyRootFilesystem: true
      capabilities: { drop: [ALL] }
{{- end -}}

{{- define "risk-model.annotations" -}}
facepal.example/model-version: {{ required "a model entry needs version" .version | quote }}
facepal.example/registry-version: {{ .registry_version | quote }}
facepal.example/model-sha256: {{ required "a model entry needs sha256" .sha256 | quote }}
{{- end -}}
