{{- define "bff.tenant" -}}
{{- $t := required "tenant is required" .Values.tenant -}}
{{- if not (regexMatch "^[a-z][a-z0-9]{1,15}$" $t) -}}{{- fail "tenant must be a tenant ID such as sbka" -}}{{- end -}}
{{- $t -}}
{{- end -}}

{{- define "bff.labels" -}}
app.kubernetes.io/name: dashboard-bff
app.kubernetes.io/part-of: facepal
app.kubernetes.io/managed-by: {{ .Release.Service }}
facepal.io/tenant: {{ include "bff.tenant" . }}
{{- end -}}

{{- define "bff.selector" -}}
app.kubernetes.io/name: dashboard-bff
{{- end -}}

{{- define "bff.image" -}}
{{ required "repository is required" .repository }}@{{ required "digest is required: images are deployed by digest" .digest }}
{{- end -}}

{{/* The bank's database and its two roles (ADR-0031). */}}
{{- define "bff.dbUrl" -}}
{{ .Values.database.url }}/dashboard_bff_{{ include "bff.tenant" . }}?sslmode={{ .Values.database.sslmode }}
{{- end -}}

{{- define "bff.vaultDb" -}}
vault.hashicorp.com/agent-inject-secret-db: {{ .path | quote }}
vault.hashicorp.com/agent-inject-template-db: |
  {{`{{- with secret "`}}{{ .path }}{{`" -}}
  db.username={{ .Data.username }}
  db.password={{ .Data.password }}
  {{- end }}`}}
{{- end -}}

{{- define "bff.podSecurity" -}}
runAsNonRoot: true
seccompProfile: { type: RuntimeDefault }
{{- end -}}

{{- define "bff.containerSecurity" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities: { drop: [ALL] }
{{- end -}}

{{/* The agent checks Vault against its CA, which it sees through the named container's mounts (ADR-0090). */}}
{{- define "bff.vaultCa" -}}
vault.hashicorp.com/agent-copy-volume-mounts: {{ . }}
vault.hashicorp.com/ca-cert: /etc/vault-ca/ca.crt
{{- end -}}
