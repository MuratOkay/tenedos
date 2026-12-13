# tenedos — Adaptive HTTP/3 & gRPC Load-Shedding Reverse Proxy

An L7 reverse proxy that treats **latency, not liveness, as the signal that matters**. When a backend
gets slow under burst traffic, static round-robin keeps feeding it, queues grow, and a partial
outage becomes a cascading failure. `tenedos` instead measures the service time of every attempt and
continuously re-derives how much concurrency each cluster can sustain — then sheds the excess,
ejects sick hosts, and keeps the healthy capacity busy.

Built with **Java 25** and **Spring Boot 4.2**. The data plane is raw Netty 4.1 (TLS/ALPN for
HTTP/1.1 + HTTP/2, QUIC/HTTP/3 over UDP) and grpc-java; the control plane is Spring MVC + Actuator +
Micrometer.

```
                        ┌──────────────────────────── control plane (Spring Boot 4.2, :24081) ─┐
                        │  /admin/state · /admin/routes · /admin/clusters · dashboard · /actuator │
                        └───────────────────────────────▲──────────────────────────────────────┘
                                                        │ live snapshots / runtime controls
   HTTP/1.1 + HTTP/2 (TLS/ALPN, :24443 tcp) ─┐          │
   HTTP/3 / QUIC      (UDP,       :24443 udp)─┼──► ┌────┴─────────────┐
   gRPC (h2c,                     :24090) ────┘    │  tenedos-core      │
                                                   │  AdaptiveEngine  │
                                                   │  · Gradient2     │
                                                   │  · breaker       │
                                                   │  · outlier       │
                                                   │  · P2C           │
                                                   │  · retry budget  │
                                                   │  · mirror sampler│
                                                   └───┬─────┬─────┬──┘
                                                       │     │     │
                                      ┌────────────────┘     │     └───────────────┐
                                      ▼                      ▼                     ▼
                               orders-1 :24001        orders-2 :24002       shadow :24010
                               gRPC     :24100        gRPC     :24101       (mirror target)
```

## What it does

| Capability | Implementation |
|---|---|
| **Adaptive concurrency limits** | Netflix-style Gradient2 per cluster (RTT gradient + queue-size additive term, multiplicative backoff on errors) plus AIMD and static limiters |
| **Outlier detection** | Envoy-style consecutive 5xx / gateway / local-origin failure counters, exponential ejection backoff, `maxEjectionPercent` and panic-threshold guards, probing with health-check-driven recovery |
| **Circuit breaking** | Per-cluster count-window breaker with correlated permits, `CLOSED → OPEN → HALF_OPEN → CLOSED` |
| **Adaptive load balancing** | Power-of-two-choices on `(inFlight+1)/weight`, latency tie-break, unknown-latency exploration; round-robin, random and least-response-time strategies |
| **Load shedding** | Priority-aware admission (route budget, global budget, adaptive cluster limit) → `503` + `Retry-After` for HTTP, `RESOURCE_EXHAUSTED` for gRPC |
| **Live traffic mirroring** | Percentage sampling (or `x-tenedos-mirror: true`), bounded fire-and-forget queue, shadow traffic never consumes primary permits |
| **Retries** | Idempotency-gated, host-excluding, paid for by a token-bucket retry budget (no retry storms) |
| **Protocols** | HTTP/1.1 + HTTP/2 on one TLS port, HTTP/3 (QUIC) on the same port over UDP, generic gRPC proxying (unary + all streaming shapes) with deadline propagation |
| **Observability** | Micrometer/Prometheus metrics, Actuator health with per-cluster details, live JSON state and a zero-build HTML dashboard |

## Quick start

Requirements: **JDK 25**, Maven 3.9+. Linux x86_64/aarch64, macOS and Windows QUIC natives ship with
the Netty HTTP/3 incubator dependency.

```bash
mvn -DskipTests package        # ~30s, builds three modules
scripts/run-demo.sh            # starts orders-1, orders-2, shadow and the proxy
```

Then open:

* dashboard — http://localhost:24081/
* live state — http://localhost:24081/admin/state
* Prometheus — http://localhost:24081/actuator/prometheus
* proxy — `https://localhost:24443` (self-signed; `curl -k`), gRPC on `localhost:24090`

```bash
curl -k --http1.1 https://localhost:24443/api/orders/42   # HTTP/1.1
curl -k --http2   https://localhost:24443/api/orders/42   # HTTP/2 via ALPN
curl -k -D - -o /dev/null https://localhost:24443/api/orders/42 | grep -i 'x-tenedos\|alt-svc'
# x-tenedos-endpoint: orders-1
# x-tenedos-attempt: 1
# alt-svc: h3=":24443"; ma=86400
```

HTTP/3 is advertised via `Alt-Svc` and served on the same port over UDP. The system `curl` here has
no HTTP/3 support, so the H3 path is verified by a real Netty QUIC client in
[`Http3TransportIntegrationTest`](tenedos-server/src/test/java/tr/bitforge/tenedos/server/it/Http3TransportIntegrationTest.java).

### Chaos demo

[`scripts/chaos-demo.sh`](scripts/chaos-demo.sh) reproduces the exact failure mode the proxy exists
to fix:

```bash
scripts/chaos-demo.sh
```

1. baseline — all `200`; the first request explores the cold host, then the faster host takes the traffic
2. `orders-1` starts answering in 1200 ms → P2C + EWMA shift traffic to `orders-2`, 40/40 succeed
3. `orders-2` slows too → Gradient2 collapses the limit from ~86 to **4** and **86 of 150**
   requests are shed with `503`/`Retry-After` in ~3 s
4. low-priority burst → **36 of 40** requests shed first
5. both backends healed → limit climbs back to 49, `30/30` requests succeed
6. `orders-1` injected with 100 % failures → **ejected** after 3 consecutive 5xx
7. healed → active health checks drive probe recovery, host restored

Captured output and interpretation: [`docs/RESULTS.md`](docs/RESULTS.md).

## Documentation

| Document | Contents |
|---|---|
| [`docs/README.md`](docs/README.md) | documentation index and reading order |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | context, modules, runtime topology, request flows, concurrency, deployment, security, trade-offs |
| [`docs/DESIGN.md`](docs/DESIGN.md) | algorithm deep dive: Gradient2, outlier detection, breaker, P2C, retries, mirroring, transport internals |
| [`docs/API.md`](docs/API.md) | headers, status codes, gRPC semantics, admin REST API, metrics catalog, snapshot schema |
| [`docs/OPERATIONS.md`](docs/OPERATIONS.md) | runbook, full configuration reference, tuning, incident playbooks, PromQL alerts, production checklist |
| [`docs/TESTING.md`](docs/TESTING.md) | test strategy, matrix, fixtures, determinism rules, coverage gaps |
| [`docs/ROADMAP.md`](docs/ROADMAP.md) | milestones, prioritised backlog, tech debt, success metrics, risks |
| [`docs/DECISIONS.md`](docs/DECISIONS.md) | ADRs (Netty pin, control plane split, JDK client, generic gRPC, buffering, and more) |
| [`docs/RESULTS.md`](docs/RESULTS.md) | captured chaos run with real numbers |

## Configuration

Everything is bound from `tenedos.*` (`tenedos-server/src/main/resources/application.yml`). The important
knobs:

| Property | Default | Meaning |
|---|---|---|
| `tenedos.http.port` | `24443` | TLS/ALPN port for HTTP/1.1 + HTTP/2 |
| `tenedos.http3.port` | `24443` | UDP port for QUIC/HTTP/3 (may equal the TCP port) |
| `tenedos.grpc.port` | `24090` | gRPC ingress (h2c generic proxy) |
| `tenedos.engine.global-max-concurrency` | `512` | proxy-wide admission guard |
| `tenedos.engine.health-check-interval-millis` | `5000` | active health check period (also drives probe recovery) |
| `tenedos.clusters[].limiter.algorithm` | `gradient2` | `gradient2`, `aimd` or `static` |
| `tenedos.clusters[].limiter.initial/min/max-limit` | `16/8/256` | adaptive limit bounds |
| `tenedos.clusters[].limiter.queue-size` | `4` | tolerated queue (additive term in Gradient2) |
| `tenedos.clusters[].outlier.*` | Envoy-like | consecutive failures, ejection base/max, `max-ejection-percent`, panic threshold, probes |
| `tenedos.clusters[].circuit.*` | `50/20/0.5/5s` | window, min requests, failure-rate threshold, open duration, half-open permits |
| `tenedos.routes[].max-concurrency` | `128` | static per-route budget |
| `tenedos.routes[].low-priority-factor` | `0.5` | share low-priority traffic may occupy |
| `tenedos.routes[].high-priority-bonus` | `1.25` | overshoot allowed for high-priority traffic |
| `tenedos.routes[].retry-*` | enabled, 2 attempts | idempotent retries on connect/timeout/protocol errors, paid from a token budget |
| `tenedos.routes[].mirror-*` | disabled | sampling percentage, target cluster, control header |

Routes are longest-prefix matches with optional host matching; specific routes always win:

```yaml
tenedos:
  routes:
    - id: orders-http
      path: /
      cluster: orders
      max-concurrency: 256
      low-priority-factor: 0.5
      high-priority-bonus: 1.25
      timeout-millis: 3000
      retry-on: [CONNECT_FAILURE, TIMEOUT, PROTOCOL_ERROR]
      mirror-enabled: true
      mirror-percentage: 10
      mirror-cluster: orders-shadow
```

## Admin API

| Method & path | Effect |
|---|---|
| `GET /admin/state` | full engine snapshot (routes, limits, in-flight, RTTs, breaker states, ejection state, counters) |
| `GET /admin/clusters`, `/admin/routes` | slices of the snapshot |
| `POST /admin/clusters/{id}/limit?limit=N` | force the adaptive limit (it re-adapts from new samples) |
| `POST /admin/clusters/{id}/breaker/open\|close` | force the circuit breaker |
| `POST /admin/clusters/{id}/endpoints/{endpoint}/eject\|restore` | force/clear outlier state |
| `POST /admin/routes/{id}/mirror?percentage=N` | change mirror sampling live |
| `GET /admin/mirror` | per-route mirror config plus sent/dropped counters |
| `GET /actuator/health` | cluster health details (available/ejected hosts, limits, circuit state) |

Metrics (Prometheus): `tenedos_requests_total{route,protocol,status,shed}`, `tenedos_request_latency_seconds`,
`tenedos_shed_total{reason}`, `tenedos_attempt_failures_total{cluster,endpoint,kind}`,
`tenedos_endpoint_ejections_total`, `tenedos_breaker_transitions_total`, `tenedos_cluster_limit`,
`tenedos_cluster_inflight`, `tenedos_cluster_ejected`, `tenedos_mirror_decisions_total`, `tenedos_retries_total`.

## Modules

| Module | Contents | Depends on |
|---|---|---|
| `tenedos-core` | the framework-free brain: limiters, breaker, outlier detector, LB, routes, retry budget, mirror sampler, `AdaptiveEngine` | nothing (JUnit/AssertJ for tests) |
| `tenedos-server` | Spring Boot 4.2 app: control plane, Netty H1/H2/H3 frontends, gRPC proxy, upstream client, metrics, admin API, dashboard | tenedos-core, Netty 4.1.122, HTTP/3 incubator 0.0.30, grpc-java 1.86 |
| `tenedos-demo` | fault-injecting upstreams (latency, 5xx, CPU burn), shadow request counters, hand-written gRPC echo service | Spring MVC, grpc-java |

### Why Netty 4.1.122 (and not Boot's Netty 4.2.x)

The QUIC/HTTP/3 incubator codec is built and tested against **Netty 4.1.122.Final**. The data plane
therefore pins that exact version, and the control plane deliberately runs on Tomcat so the two
never share Netty internals. gRPC uses `grpc-netty-shaded`, so its Netty copy is fully isolated from
ours. This is the kind of dependency-boundary decision that belongs in a design doc — see
[`docs/DESIGN.md`](docs/DESIGN.md).

## Tests

```bash
mvn test     # 65 tests: 51 core unit tests + 14 end-to-end transport tests
```

| Suite | What it proves |
|---|---|
| `Gradient2LimiterTest`, `AimdLimiterTest`, `SlidingTimeWindowTest` | limit growth/backoff math, RTT windowing, ceilings, bounds |
| `CircuitBreakerTest` | trip/half-open/close transitions, stale-permit safety |
| `OutlierDetectorTest` | ejection classes, exponential backoff, max-ejection and panic guards, probing |
| `LoadBalancersTest`, `RouteTableTest`, `RetryBudgetTest` | selection/exploration, precedence, retry tokens |
| `AdaptiveEngine*Test` | admission order, priority shaping, shed reasons, retries with host exclusion, mirror sampling |
| `HttpTransportIntegrationTest` | real TLS/ALPN, HTTP/1.1 **and** HTTP/2, body relay, 404s, shedding headers, retry exclusion, forced breaker, mirroring, Prometheus output |
| `GrpcTransportIntegrationTest` | generic unary proxying without stubs, status/trailer propagation, `RESOURCE_EXHAUSTED` shedding |
| `Http3TransportIntegrationTest` | a real Netty QUIC/H3 client against the UDP data plane |

## IDE setup and troubleshooting

The project targets **Java 25**; the language server must use a JDK 25 runtime. Open the folder
directly or use the provided `tenedos.code-workspace`. The committed `.vscode/settings.json` enables
Maven auto-import, maps `JavaSE-25` to `/usr/lib/jvm/bellsoft-java25-amd64`, excludes `target/` from
analysis and disables the NetBeans javac fork (it crashes on a record construct; see ADR-011).

If the Problems panel shows thousands of “cannot be resolved” errors after a refactor or rename:

1. `mvn -q -DskipTests install` — make the parent/core artifacts resolvable from `~/.m2`.
2. In VS Code run **Java: Clean Java Language Server Workspace** and reload the window.
3. Ensure the workspace is the project folder (`tenedos.code-workspace`), not a parent directory.
4. Confirm the Java runtime: **Java: Configure Java Runtime** → `JavaSE-25` is the JDK above.

The Oracle (NetBeans) Java extension is redundant here and is listed under
`unwantedRecommendations`; the Red Hat Java extension (part of the Java pack) is the supported one.

## Known limitations

* **Request bodies are aggregated** (default 16 MiB) before forwarding. Response bodies stream with
  backpressure. Streaming request bodies would need a different upstream transport than the JDK
  client; it is a deliberate trade-off, not an oversight.
* **Upstream transport is `java.net.http` HTTP/1.1** (connection-pooled). That keeps the proxy small
  and predictable; HTTP/2/h2c upstream selection is a future option.
* **Route/cluster topology is startup configuration.** Limits, mirroring, breaker and ejection state
  are adjustable at runtime; adding routes requires a restart.
* The development keystore is self-signed and committed; replace `tenedos.tls.*` in production.
* gRPC proxying is message-level generic: it does not expose per-message metrics or protobuf-aware
  retries (retries are disabled for gRPC by design — a unary call may have executed).
* HTTP/3 support comes from an incubator codec; the pinned Netty version must move with it.
* There is one adaptive limiter per **cluster**, not per host. A single slow host inside an otherwise
  healthy cluster is handled by latency-aware host selection (and outlier ejection for failures)
  rather than by shrinking the cluster limit — which is the correct policy as long as the cluster has
  spare healthy capacity.

## Repository layout

```
pom.xml                     parent (Boot 4.2.0, Java 25, Netty 4.1.122, gRPC 1.86)
tenedos-core/               pure-Java adaptive engine + unit tests
tenedos-server/             Spring Boot control plane + Netty/gRPC data plane + integration tests
  src/main/resources/tls/   dev-only self-signed PKCS#12 keystore
  src/main/resources/static/index.html   live dashboard
tenedos-demo/               fault-injecting backends (HTTP + gRPC) for the demo
scripts/run-demo.sh         start the whole topology
scripts/chaos-demo.sh       the failure scenario from docs/RESULTS.md
scripts/stop-demo.sh        stop it
docs/                       ARCHITECTURE, DESIGN, API, OPERATIONS, TESTING, ROADMAP, DECISIONS, RESULTS
.vscode/                    Java 25 / Maven import settings and extension recommendations
tenedos.code-workspace      multi-root entry point with the same settings
```
