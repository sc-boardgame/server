{{/*
Name helpers — the standard Helm shapes, kept verbatim so anyone who has read another chart
already knows what they do.

The manager installs with releaseName `game-<shortId>`, so `fullname` is that name and every
resource in the release shares it. Names derive from the RELEASE, never from `game.id`: that
keeps `helm install foo .` working by hand, and means a name and its resources cannot disagree.
*/}}
{{- define "sc-game-server.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{- define "sc-game-server.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{- define "sc-game-server.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Labels. The three sc-boardgame.io ones are the manager's convention (contracts.md §6) and are the
reason "find everything belonging to game X" and "find everything the manager created" are each a
single selector.
*/}}
{{- define "sc-game-server.labels" -}}
helm.sh/chart: {{ include "sc-game-server.chart" . }}
{{ include "sc-game-server.selectorLabels" . }}
{{- if .Chart.AppVersion }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
{{- end }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/part-of: sc-boardgame
sc-boardgame.io/component: game-server
{{- with .Values.game.id }}
sc-boardgame.io/game-id: {{ . | quote }}
{{- end }}
{{- with .Values.commonLabels }}
{{ toYaml . }}
{{- end }}
{{- end }}

{{- define "sc-game-server.selectorLabels" -}}
app.kubernetes.io/name: {{ include "sc-game-server.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{- define "sc-game-server.serviceAccountName" -}}
{{- if .Values.serviceAccount.create }}
{{- default (include "sc-game-server.fullname" .) .Values.serviceAccount.name }}
{{- else }}
{{- default "default" .Values.serviceAccount.name }}
{{- end }}
{{- end }}

{{/*
Fully-qualified image reference. A digest pins the exact bytes and wins over a tag; a tag falls
back to the chart's appVersion — which CI stamps with the image built alongside this chart — so a
values file that sets no tag still renders something traceable rather than `:latest`.
*/}}
{{- define "sc-game-server.image" -}}
{{- $registry := .Values.image.registry | trimSuffix "/" -}}
{{- $repo := .Values.image.repository | trimPrefix "/" -}}
{{- $base := ternary $repo (printf "%s/%s" $registry $repo) (empty $registry) -}}
{{- if .Values.image.digest -}}
{{- printf "%s@%s" $base .Values.image.digest -}}
{{- else -}}
{{- printf "%s:%s" $base (default .Chart.AppVersion .Values.image.tag) -}}
{{- end -}}
{{- end }}

{{/*
The JDBC URL the server connects with. Assembled here rather than exposed as a value because the
server takes a single SCBG_DB_URL while the manager thinks in host/port/database — and a
hand-written URL is one typo away from a container that fails startup with a driver error.
*/}}
{{- define "sc-game-server.jdbcUrl" -}}
{{- printf "jdbc:postgresql://%s:%v/%s"
      (required "database.host is required when database.enabled" .Values.database.host)
      (required "database.port is required when database.enabled" .Values.database.port)
      (required "database.name is required when database.enabled" .Values.database.name) -}}
{{- end }}

{{/*
The engine seat roster as SCBG_PLAYERS. Rendered through a helper so the join and the
required-check live in one place; the ORDER of this list is the game's turn order.
*/}}
{{- define "sc-game-server.players" -}}
{{- $players := .Values.game.players -}}
{{- if not $players -}}
{{- fail "game.players must name at least two seats — a game server with no roster has nothing to serve" -}}
{{- end -}}
{{- join "," $players -}}
{{- end }}
