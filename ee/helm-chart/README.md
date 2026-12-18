# Gentics Mesh Helm Chart

## Introduction

This chart bootstraps a Gentics Mesh Enterprise installation

## Links

* [Installation Guide](https://www.gentics.com/cmp8/operations/kubernetes/installation)
* [Documentation](https://www.gentics.com/mesh/docs/getting-started/)
* [Changelog](https://www.gentics.com/cmp/changelog/)

## Tracing (OpenTelemetry)

The Mesh image contains the OpenTelemetry Java agent and the Mesh extension with the sampler `gentics_mesh`.
Tracing is switched on with `otel.enabled` (or `global.otel.enabled` under the CMP umbrella chart) and exports to
`otel.endpoint` (see the `otel` block in `values.yaml`).

* The sampler traces incoming requests (except health, event bus and monitoring endpoints) and background work
  (jobs such as migrations, index syncs, search bulk requests, binary checks).
* Override the sampler or other agent settings with `extraEnv`, e.g. `OTEL_TRACES_SAMPLER=always_off`.
* Limit the trace size of migrations and index syncs with `MESH_TRACING_MAX_BATCH_SPANS` (default 1000) and
  `MESH_TRACING_DETAILED_BATCHES` (default 5) in `extraEnv`.
* The logging configuration of the chart (`config/common/logback.xml`, used unless `logging.logback` is set) adds
  ` trace_id=<trace ID>` to the log lines.

Details: page "Tracing" of the Mesh documentation (`doc/src/main/hugo/content/docs/tracing.asciidoc` in the Mesh repository).

## Update dependency charts

Set gentics-common `version` in `Chart.yml`
```bash
helm dependency update
```

## Building / Release

Helm chart is automatically built with a mesh-enterprise release