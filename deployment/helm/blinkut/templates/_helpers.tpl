{{/* A fixed prefix makes a numeric release name safe for Service DNS. */}}
{{- define "blinkut.base" -}}
{{- if gt (len .Release.Name) 36 }}{{ fail "Use a release name of at most 36 characters" }}{{ end -}}
b-{{ .Release.Name }}
{{- end }}

{{- define "blinkut.selector" -}}
app.kubernetes.io/name: blinkut
app.kubernetes.io/instance: {{ .root.Release.Name | quote }}
app.kubernetes.io/component: {{ .name | quote }}
{{- end }}

{{- define "blinkut.secret" -}}
{{ default (printf "%s-%s" (include "blinkut.base" .) .Values.profile) .Values.existingSecret }}
{{- end }}

{{- define "blinkut.env" -}}
- name: {{ .var }}
  valueFrom:
    secretKeyRef:
      name: {{ include "blinkut.secret" .root }}
      key: {{ .key }}
{{- end }}

{{- define "blinkut.claim" -}}
- metadata:
    name: data
  spec:
    accessModes: [ReadWriteOnce]
    {{- with .root.Values.local.storageClass }}
    storageClassName: {{ . | quote }}
    {{- end }}
    resources:
      requests:
        storage: {{ .size }}
{{- end }}

{{- define "blinkut.safe" -}}
{{- $v := .Values -}}
{{- if not (has $v.profile (list "private" "evaluation" "production")) }}{{ fail "Unknown profile" }}{{ end -}}
{{- if eq $v.profile "production" -}}
  {{- if or $v.local.enabled $v.payment.mockCallbacks (not $v.existingSecret) }}{{ fail "Production requires external infrastructure, an existing secret and disabled mock callbacks" }}{{ end -}}
{{- else if not $v.local.enabled }}{{ fail "Use a production profile for external services" }}
{{- end -}}
{{- if and $v.ingress.enabled (ne $v.profile "production") }}{{ fail "Ingress is restricted to production" }}{{ end -}}
{{- if not (and $v.image.prefix $v.image.tag) }}{{ fail "Set the image prefix and tag" }}{{ end -}}
{{- if and $v.autoscaling.enabled (not $v.resources.requests.cpu) }}{{ fail "HPA requires a CPU request" }}{{ end -}}
{{- range $name, $svc := $v.services -}}
{{- if or (lt (int $svc.replicas) 1) (and $v.autoscaling.enabled (gt (int $svc.replicas) (int $svc.maximum))) }}{{ fail (printf "Invalid replica range for %s" $name) }}{{ end -}}
{{- end -}}
{{- end }}
