# tenedos documentation

`tenedos` is an adaptive HTTP/3 and gRPC load-shedding reverse proxy. The documentation is split by
audience so you can go straight to what you need.

| Document | Audience | What it answers |
|---|---|---|
| [ARCHITECTURE.md](ARCHITECTURE.md) | everyone | How the system is put together: modules, processes, request flows, concurrency, deployment, trade-offs |
| [DESIGN.md](DESIGN.md) | engineers | The algorithms in depth: Gradient2 math, outlier ejection, circuit breaker, P2C, retries, mirroring, transport internals |
| [API.md](API.md) | client & operator | Headers, status codes, admin REST API, metrics catalog, snapshot schema |
| [OPERATIONS.md](OPERATIONS.md) | operators | Runbook, configuration reference, tuning, incident playbooks, PromQL alerts, production checklist |
| [TESTING.md](TESTING.md) | contributors | Test strategy, matrix, how to run, determinism rules, coverage gaps |
| [ROADMAP.md](ROADMAP.md) | everyone | Current status, milestones, prioritised backlog, tech debt, success metrics |
| [DECISIONS.md](DECISIONS.md) | engineers | Architecture decision records (ADRs) and their consequences |
| [RESULTS.md](RESULTS.md) | everyone | A captured chaos run with real numbers and interpretation |

Suggested reading order:

1. New to the project: **ARCHITECTURE** → **DESIGN** → **RESULTS**
2. Integrating a client: **API**
3. Running it: **OPERATIONS**
4. Contributing: **TESTING** → **DECISIONS** → **ROADMAP**

## Conventions used in these documents

* All configuration lives under the `tenedos.*` prefix (`tenedos-server/src/main/resources/application.yml`).
* Proxy-specific HTTP headers are prefixed `x-tenedos-`.
* Prometheus metrics are named `tenedos_*` (Micrometer names use dots, e.g. `tenedos.requests`).
* Ports in examples: `24443` (TLS H1/H2 + QUIC H3), `24090` (gRPC), `24081` (admin), `24001/24002`
  (demo backends), `24010` (shadow backend), `24100/24101` (demo gRPC backends).
* Maven modules: `tenedos-core`, `tenedos-server`, `tenedos-demo`.
