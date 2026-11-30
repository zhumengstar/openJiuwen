{{- define "consumer.name" -}}
{{- .Release.Name | trunc 40 | trimSuffix "-" -}}
{{- end -}}
{{- define "consumer.labels" -}}
app.kubernetes.io/name: consumer-cce
app.kubernetes.io/instance: {{ .Release.Name | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service | quote }}
{{- end -}}
{{- define "consumer.image" -}}
{{- $image := required (printf "Missing resolved image %s" .id) (index .root.Values.global.resolvedImages .id) -}}
{{- if not (regexMatch "^[^/[:space:]]+/[^[:space:]@]+@sha256:[0-9a-f]{64}$" $image) -}}
{{- fail (printf "Image %s requires a complete manifest digest reference" .id) -}}
{{- end -}}
{{- $image -}}
{{- end -}}
{{- define "consumer.pullSecrets" -}}
{{- with .Values.global.imageDelivery.pullSecretNames }}
imagePullSecrets:
{{- range . }}
  - name: {{ . | quote }}
{{- end }}
{{- end }}
{{- end -}}
{{- define "consumer.authEnv" -}}
- name: AUTH_SERVER_ISSUER
  value: {{ .Values.global.auth.issuer | quote }}
- name: AUTH_SERVER_AUDIENCE
  value: {{ .Values.global.auth.audience | quote }}
- name: AUTH_SERVER_ADMIN_TOKEN
  valueFrom:
    secretKeyRef: {{ .Values.sharedAuth.adminTokenSecret | toJson }}
{{- end -}}
{{- define "consumer.runtimeEnv" -}}
- name: PROJECT_ROOT
  value: /app/.onto-runtime
- name: PYTHONUNBUFFERED
  value: "1"
- name: CHAT_STORAGE_DIR
  value: /app/.onto-runtime/data/chats
- name: EXECUTION_STORAGE_DIR
  value: /app/.onto-runtime/data/executions
- name: AUTH_SERVER_URL
  value: {{ printf "http://%s-auth:5056" (include "consumer.name" .) | quote }}
{{ include "consumer.authEnv" . }}
- name: MODELING_SERVICE_TOKEN
  valueFrom:
    secretKeyRef: {{ .Values.global.integration.serviceTokenSecret | toJson }}
- name: MCP_TOKEN_SECRET
  valueFrom:
    secretKeyRef: {{ .Values.consumer.mcp.tokenSecret | toJson }}
- name: MCP_PUBLIC_BASE_URL
  value: {{ .Values.consumer.mcp.publicBaseUrl | quote }}
{{- end -}}

{{- define "consumer.nodeSelector" -}}
{{- $platform := required "Chart annotation consumer.cce/platform is required" (index .root.Chart.Annotations "consumer.cce/platform") -}}
{{- if not (has $platform (list "linux-amd64" "linux-arm64")) -}}
{{- fail "Chart platform must be linux-amd64 or linux-arm64" -}}
{{- end -}}
{{- $arch := trimPrefix "linux-" $platform -}}
{{- $selector := deepCopy (.selector | default dict) -}}
{{- $configuredArch := index $selector "kubernetes.io/arch" -}}
{{- if and $configuredArch (ne $configuredArch $arch) -}}
{{- fail "nodeSelector architecture conflicts with package platform" -}}
{{- end -}}
{{- $_ := set $selector "kubernetes.io/arch" $arch -}}
{{- $selector | toJson -}}
{{- end -}}
