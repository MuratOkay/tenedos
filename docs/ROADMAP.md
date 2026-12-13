# Roadmap

## Vision

Make `tenedos` the reference example of a **latency-aware** L7 proxy: small enough to read, correct
enough to trust under real failure, and observable enough to operate without guessing.

Non-goals for the 1.x line: service mesh control plane, mTLS certificate issuance, request
transformation, and a plugin ecosystem.

Status: **0.1.0 (current)** — feature-complete for the adaptive load-shedding story, verified by 65
tests and a reproducible chaos run. Production use requires the hardening items below.

## Milestone 0.1 — foundation (done)

- [x] Gradient2, AIMD and static concurrency limiters with deterministic tests
- [x] Circuit breaker with correlated half-open permits
- [x] Outlier detection with exponential ejection, panic/max-ejection guards and probing
- [x] P2C, round-robin, random and least-response-time balancing
- [x] HTTP/1.1 + HTTP/2 (TLS/ALPN), HTTP/3 (QUIC), generic gRPC proxy
- [x] Priority-aware shedding, retry budget, deadline propagation
- [x] Live traffic mirroring with bounded queue
- [x] Admin API, dashboard, Actuator health, Prometheus metrics
- [x] Fault-injecting demo, chaos script, captured results

## Milestone 0.2 — production hardening

Theme: make the proxy safe to put in front of real traffic.

| Item | Why | Acceptance criteria |
|---|---|---|
| Admin authentication (bearer token or mTLS) | mutating endpoints are currently open | unauthenticated `/admin/**` returns 401; token configured via env |
| mTLS / cert reload | dev keystore is static | keystore hot-reload without restart; expired cert fails health |
| Graceful drain | rolling restarts should not shed live requests | SIGTERM: stop accepting, finish in-flight, then exit; integration test |
| Request body limits per route | global 16 MiB is coarse | per-route `max-body-bytes`, 413 with error body |
| Concurrency-safe config reload | routes/clusters need restart today | reload from file/ConfigMap with validation and atomic swap |
| Structured access logs | debugging needs request correlation | JSON log with request id, route, endpoint, status, shed reason |
| OpenTelemetry traces | metrics lack per-request causality | span per attempt with route/cluster/endpoint attributes |

## Milestone 0.3 — adaptive depth

Theme: better decisions for heterogeneous fleets and expensive calls.

| Item | Why | Acceptance criteria |
|---|---|---|
| Per-host adaptive limiters | one slow host should shrink *its* share, not the cluster's | host limit derived from host RTT; selection skips saturated hosts |
| Streaming request bodies | aggregation blocks large uploads | chunked upload forwarded with backpressure; gRPC unaffected |
| HTTP/2 upstream | some backends only expose h2c | configurable upstream protocol; connection reuse preserved |
| Hedged requests (opt-in) | tail latency for idempotent reads | second attempt after p95, cancelled on first success |
| Retry budgets per endpoint | today the budget is route-scoped | per-host token buckets and `Retry-After` awareness |
| Adaptive timeout | fixed route timeout is crude | timeout = max(floor, k × EWMA) per cluster |

## Milestone 0.4 — operations at scale

Theme: fleet-level ergonomics.

| Item | Why |
|---|---|
| Kubernetes manifests + readiness/liveness probes | run as a Deployment/DaemonSet |
| xDS-style discovery (or a file-based watcher) | endpoints change without restarts |
| Multi-instance state export (optional) | capacity dashboards across replicas |
| Built-in benchmark harness (HTTP/2 + H3 load generator) | reproducible performance claims |
| Helm chart with sane defaults | one-command install |

## Milestone 1.0 — GA

- Threat model and security review documented
- Soak tests (24 h) with memory/leak checks
- SLOs and error budgets documented with alert rules
- API/config stability guarantee and migration guide
- Published performance envelope (throughput, p99, memory per 1k RPS) per protocol

## Prioritised backlog

| Priority | Item | Rationale |
|---|---|---|
| P0 | Admin auth, cert reload, graceful drain | security and safe restarts |
| P0 | Config reload | avoids restart-induced shedding |
| P1 | Per-host limiters | biggest algorithmic improvement for mixed fleets |
| P1 | Structured access logs + OTel | operability/debuggability |
| P1 | Streaming request bodies | unlocks uploads and long-lived requests |
| P2 | HTTP/2 upstream, hedging, adaptive timeouts | latency refinements |
| P2 | Kubernetes/Helm/assets | distribution |
| P2 | Benchmark harness | evidence for tuning |

## Tech debt register

| Item | Impact | Plan |
|---|---|---|
| `tenedos-core` uses `java.util.Random` (thread-safe but coarse) | negligible | replace with `SplittableRandom` per call site if contention is measured |
| Mirroring metrics count only dispatch, not shadow status | limited canary insight | add shadow status histogram |
| Route matching is prefix-only | no regex/header routing | extend `Route` with matchers when needed |
| One keystore for TCP and QUIC | rotation requires restart | integrate with 0.2 cert reload |
| H3 incubator pinned to Netty 4.1.122 | upgrade coupling | track upstream; remove when Netty 4.2 support lands |
| Demo gRPC service hand-written (no protoc) | intentional simplicity | keep as an example, not a library |

## Success metrics

| Metric | Target |
|---|---|
| Requests shed under 2× capacity (both backends slow) | ≥ 50 % shed, p99 latency ≤ 2× service time |
| Recovery after healing | limit ≥ 50 % of baseline within 30 requests |
| Host ejection precision | no ejection when failure rate < 5 % |
| False-positive ejection | 0 in chaos runs |
| Retry amplification | retries ≤ 20 % of requests (budget enforced) |
| Memory per 1k concurrent requests | bounded by `max-body-bytes` × in-flight + fixed overhead |

## Risks

| Risk | Mitigation |
|---|---|
| H3 incubator/browser interoperability changes | protocol tests with Netty client; feature flag to disable H3 |
| Adaptive limit oscillation | min/max clamps, smoothing via windows, chaos regression tests |
| Admin API exposed by misconfiguration | default bind to localhost in deployment templates (0.2) |
| Generic gRPC proxy passes malformed frames | rely on grpc-java framing; max message size enforced |
