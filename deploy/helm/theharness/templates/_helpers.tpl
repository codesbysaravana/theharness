{{- define "theharness.labels" -}}
app.kubernetes.io/part-of: theharness
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version }}
{{- end }}

{{/* Repository for one of our images. An empty registry means a locally loaded image, which is how
kind works: the tag alone, no leading slash. */}}
{{- define "theharness.image" -}}
{{- if .root.Values.image.registry -}}
{{ .root.Values.image.registry }}/theharness/{{ .name }}:{{ .root.Values.image.tag }}
{{- else -}}
theharness/{{ .name }}:{{ .root.Values.image.tag }}
{{- end -}}
{{- end }}

{{/* The sandbox image: the value when set, otherwise the registry shape. */}}
{{- define "theharness.sandboxImage" -}}
{{- if .Values.sandbox.image -}}
{{ .Values.sandbox.image }}
{{- else -}}
{{ include "theharness.image" (dict "root" . "name" "sandbox") }}
{{- end -}}
{{- end }}

{{/* Environment that turns the OpenTelemetry Java agent on and points it at the collector. */}}
{{- define "theharness.otelEnv" -}}
{{- if .root.Values.otel.enabled }}
- name: JAVA_TOOL_OPTIONS
  value: -javaagent:{{ .root.Values.otel.agentPath }}
- name: OTEL_SERVICE_NAME
  value: {{ .service }}
- name: OTEL_EXPORTER_OTLP_PROTOCOL
  value: http/protobuf
- name: OTEL_EXPORTER_OTLP_TRACES_ENDPOINT
  value: {{ .root.Values.otel.endpoint }}/v1/traces
- name: OTEL_TRACES_SAMPLER
  value: parentbased_always_on
- name: OTEL_METRICS_EXPORTER
  value: none
- name: OTEL_LOGS_EXPORTER
  value: none
- name: OTEL_AWS_APPLICATION_SIGNALS_ENABLED
  value: "false"
- name: K8S_POD_NAME
  valueFrom: {fieldRef: {fieldPath: metadata.name}}
- name: K8S_NAMESPACE
  valueFrom: {fieldRef: {fieldPath: metadata.namespace}}
- name: OTEL_RESOURCE_ATTRIBUTES
  value: deployment.environment={{ .root.Values.otel.environment }},k8s.pod.name=$(K8S_POD_NAME),k8s.namespace.name=$(K8S_NAMESPACE)
{{- end }}
{{- end }}
