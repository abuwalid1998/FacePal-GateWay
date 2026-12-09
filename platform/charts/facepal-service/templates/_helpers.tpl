{{- define "svc.name" -}}
{{- required "values.name is required" .Values.name -}}
{{- end -}}

{{- define "svc.labels" -}}
app.kubernetes.io/name: {{ include "svc.name" . }}
app.kubernetes.io/part-of: facepal
app.kubernetes.io/managed-by: {{ .Release.Service }}
facepal.io/cell: {{ required "values.cell is required" .Values.cell }}
{{- end -}}

{{- define "svc.selector" -}}
app.kubernetes.io/name: {{ include "svc.name" . }}
{{- end -}}
