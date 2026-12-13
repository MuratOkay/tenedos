# Architecture

## 1. Scope

`tenedos` is an L7 reverse proxy that fronts HTTP/1.1, HTTP/2, HTTP/3 and gRPC backends. Its job is
to keep request latency bounded when a backend degrades by **shedding load early**, **ejecting sick
hosts**, and **routing around slowness**, while exposing enough state to operate it safely.

Out of scope: service discovery, authentication/authorization, TLS termination for arbitrary client
certificates, request/response transformation, and persistent storage.

## 2. Design principles

1. **Latency is the primary signal.** Liveness checks cannot see a backend that is merely slow;
   service time can.
2. **Reject early, reject cheaply.** Admission decisions happen before any upstream connection,
   in a fixed order, and every rejection releases exactly the permits it acquired.
3. **Feedback loops are independent.** The limiter, breaker and outlier detector observe the same
   attempts but make different decisions; one cannot mask a problem in another.
4. **The core is framework-free.** All algorithms live in `tenedos-core` with an injectable clock and
   no Spring/Netty dependency, so they are deterministic to test.
5. **Data plane and control plane are isolated.** A slow admin call or a GC pause in MVC must not
   touch the proxy's event loops; a proxy overload must not take down health/metrics.
6. **Fail fast at startup.** Invalid limits, unknown cluster references and empty endpoint lists stop
   the process instead of producing a half-configured proxy.

## 3. System context

```mermaid
flowchart LR
    subgraph clients[Clients]
        C1[HTTP/1.1]
        C2[HTTP/2]
        C3[HTTP/3 QUIC]
        C4[gRPC]
        OPS[Operator / Prometheus]
    end

    subgraph proxy[tenedos-server process]
        F1[TLS/ALPN frontend<br/>:24443 tcp]
        F2[QUIC/H3 frontend<br/>:24443 udp]
        F3[gRPC frontend<br/>:24090 h2c]
        ENG[AdaptiveEngine<br/>tenedos-core]
        ADM[Admin API / Actuator<br/>:24081]
    end

    subgraph backends[Upstreams]
        B1[orders-1<br/>HTTP :24001 / gRPC :24100]
        B2[orders-2<br/>HTTP :24002 / gRPC :24101]
        S1[shadow<br/>HTTP :24010]
    end

    C1 --> F1
    C2 --> F1
    C3 --> F2
    C4 --> F3
    OPS --> ADM
    F1 --> ENG
    F2 --> ENG
    F3 --> ENG
    ADM --> ENG
    ENG --> B1
    ENG --> B2
    ENG -.mirrored traffic.-> S1
```

## 4. Module map and dependency rules

```
tenedos-parent (pom)
├── tenedos-core        pure Java 25, zero runtime dependencies
├── tenedos-server      Spring Boot 4.2 + Netty 4.1.122 + HTTP/3 incubator + grpc-java
└── tenedos-demo        Spring MVC + grpc-java fault-injecting backend
```

| Module | Packages | Responsibility | May depend on |
|---|---|---|---|
| `tenedos-core` | `tr.bitforge.tenedos.core.*` | limiters, breaker, outlier detector, LB, routes, retry budget, mirror sampling, `AdaptiveEngine`, snapshots | JDK only |
| `tenedos-server` | `tr.bitforge.tenedos.server.*` | configuration binding, Netty transports, gRPC bridge, upstream client, admin API, metrics, dashboard | `tenedos-core` |
| `tenedos-demo` | `tr.bitforge.tenedos.demo.*` | demo HTTP + gRPC backends with runtime fault injection and shadow counters | Spring MVC, grpc-java |

Dependency rules enforced by the build:

* `tenedos-core` must never import `org.springframework`, `io.netty`, `io.grpc`, or Micrometer.
  Metrics are published through the `ProxyMetrics` SPI and bound in `tenedos-server`.
* `tenedos-server` owns all framework code; the engine is constructed from plain objects in
  `CoreConfiguration`.
* `tenedos-demo` is independent of the proxy modules — it only speaks HTTP and gRPC.

## 5. Runtime topology

| Listener | Protocol | Default port | TLS | Owner |
|---|---|---|---|---|
| HTTP ingress | HTTP/1.1 + HTTP/2 (ALPN) | `24443/tcp` | TLS 1.3/1.2, self-signed dev cert | `HttpFrontendServer` |
| HTTP/3 ingress | QUIC + HTTP/3 | `24443/udp` | QUIC TLS 1.3 | `Http3FrontendServer` |
| gRPC ingress | HTTP/2 cleartext (h2c) | `24090/tcp` | none (terminate elsewhere if needed) | `GrpcProxyServer` |
| Control plane | HTTP (Spring MVC/Tomcat) | `24081/tcp` | none by default | Spring Boot |
| Upstream HTTP | HTTP/1.1 via `java.net.http` | ephemeral | per endpoint scheme | `UpstreamClient` |
| Upstream gRPC | HTTP/2 via grpc-java | ephemeral | per endpoint scheme | `GrpcChannelPool` |

Ports are not registered anywhere; the proxy is a plain process. Configuration is immutable at
startup except for the live controls listed in [API.md](API.md).

## 6. Lifecycle of a request

### 6.1 HTTP (H1, H2, H3)

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant F as Netty frontend
    participant E as AdaptiveEngine
    participant P as Permits (breaker/budgets/limiters)
    participant U as UpstreamClient
    participant X as Backend

    C->>F: request (TLS/ALPN or QUIC)
    F->>E: begin(ProxyRequest)
    E->>P: breaker → route budget → global budget → cluster limit
    alt rejection
        P-->>E: no permit
        E-->>F: Attempt(SHED, reason)
        F-->>C: 503 + Retry-After + x-tenedos-shed
    else admitted
        P-->>E: permits
        E->>X: pick endpoint (P2C + outlier state)
        E-->>F: Attempt(FORWARD, endpoint)
        F->>U: send(target, sanitized headers, body)
        U->>X: HTTP/1.1 request
        X-->>U: status + headers + stream
        U-->>F: UpstreamResponse
        F->>E: attempt.complete(status, rtt)
        E->>P: feedback (limiter RTT, breaker, outlier, EWMA)
        F-->>C: streamed response (chunked / H2 frames / H3 frames)
    end
```

Details that matter at this level:

* The request body is aggregated before admission, so a rejected request does not open an upstream
  connection (see ADR-005).
* The response head is written from the event loop; the body is pumped from a virtual thread with
  backpressure on each Netty write.
* `Attempt.complete/fail/close` is idempotent, so a client disconnect racing a backend response
  cannot double-release permits.

### 6.2 gRPC

```mermaid
sequenceDiagram
    autonumber
    participant C as gRPC client
    participant S as GrpcProxyServer
    participant E as AdaptiveEngine
    participant U as ClientCall
    participant X as Backend

    C->>S: /service/method (h2c)
    S->>E: begin(ProxyRequest.grpc)
    alt shed
        E-->>S: SHED
        S-->>C: RESOURCE_EXHAUSTED / UNAVAILABLE
    else forward
        E-->>S: endpoint
        S->>U: start(deadline = min(grpc-timeout, route timeout))
        C->>S: messages
        S->>U: buffered messages (flow controlled)
        U->>X: forwarded call
        X-->>U: messages + trailers
        U-->>S: onMessage / onClose
        S-->>C: messages + status + trailers
        S->>E: complete/fail(status, rtt)
    end
```

### 6.3 Mirroring

```mermaid
sequenceDiagram
    autonumber
    participant F as Frontend
    participant E as AdaptiveEngine
    participant Q as Mirror queue
    participant S as Shadow backend

    F->>E: begin(request)
    E-->>F: Attempt(mirror=true, mirrorEndpoint)
    F->>Q: dispatch (non-blocking)
    Q->>S: x-tenedos-shadow: true
    S-->>Q: response (discarded)
    F-->>F: primary request continues independently
```

## 7. Control plane and state

The data plane is stateless with respect to configuration; `AdaptiveEngine` holds the only mutable
runtime state:

| State | Owner | Lifetime | Exposed as |
|---|---|---|---|
| Limits, in-flight counts, RTT windows | `ConcurrencyLimiter` per cluster | process | `EngineSnapshot` / `tenedos_cluster_*` |
| Breaker window and state | `CircuitBreaker` per cluster | process | `CircuitSnapshot` / gauge |
| Consecutive failures, ejection, probing | `OutlierDetector` per cluster | process | `HostHealth` |
| Endpoint EWMA and counters | `Endpoint` | process | `EndpointSnapshot` |
| Retry tokens | `RetryBudget` per route | process | snapshot counters |
| Mirror overrides | `AdaptiveEngine` map | process | `/admin/mirror` |

The control plane (`AdminController`, `MaintenanceScheduler`, `ActiveHealthChecker`, Micrometer
binders) only reads snapshots or invokes narrow mutators (force limit, force breaker, eject/restore,
change mirror percentage). This keeps the data plane free of admin I/O.

## 8. Concurrency model

| Work | Thread / executor | Rule |
|---|---|---|
| Socket I/O, HTTP parsing, admission, response head | Netty event loops | never block |
| Response body relay | virtual thread per active response | waits on Netty write futures |
| Request aggregation | Netty `HttpObjectAggregator` | bounded by `max-body-bytes` |
| Active health checks | virtual threads, parallel | bounded by per-check timeout |
| Shadow traffic | dedicated pool + bounded queue | drop on overflow |
| gRPC forwarding | grpc-java executors | message copy + flow control |
| Admin/metrics/health | Tomcat threads | never touches event loops |
| Maintenance (ejection expiry) | Spring `@Scheduled` | O(hosts) sweep |

The clock is injected (`Clock`) into the core; production uses `System.nanoTime`, tests use
`MutableClock`. This is what makes every window/ejection test deterministic.

## 9. Deployment and scaling

* One process per proxy instance; scale horizontally behind an L4 load balancer (TCP + UDP for H3).
* Each instance keeps its own adaptive state. This is acceptable because the limiter is a per-client
  concurrency controller; global coordination would add latency and failure modes.
* Sticky routing is not required. HTTP/2 and HTTP/3 connection reuse happen per client connection.
* The control plane can be bound to localhost/firewalled in production; it exposes mutating endpoints.
* The demo keystore must be replaced by a real certificate; QUIC requires TLS 1.3.

## 10. Security notes

* TLS is terminated in-process with a PKCS#12 keystore (`tenedos.tls.*`). The committed keystore is a
  development artifact only.
* Admin endpoints have no authentication; treat the control port as internal.
* Forwarding headers (`x-forwarded-*`) are appended, not trusted for authentication decisions.
* Request bodies are buffered up to a configurable limit to bound memory per connection.
* gRPC metadata is forwarded with binary keys preserved; no header is interpreted for authorization.

## 11. Observability

* Metrics: Micrometer → `/actuator/prometheus`, namespaced `tenedos_*` (see [API.md](API.md)).
* Health: `/actuator/health` with per-cluster availability, limit, in-flight, breaker state.
* Introspection: `/admin/state` returns the full `EngineSnapshot` consumed by the dashboard.
* Logs: Netty/Spring at INFO, proxy internals at DEBUG (per-request lines are DEBUG to keep the hot
  path quiet).

## 12. Quality attributes and trade-offs

| Attribute | How it is addressed | Trade-off |
|---|---|---|
| Latency under overload | adaptive limit + early shedding | some requests fail fast instead of queueing |
| Availability | outlier ejection + panic guards | capped ejection can keep a bad host in rotation |
| Correctness of retries | idempotency + host exclusion + budget | not all failure classes are retried |
| Operability | snapshots, admin actions, metrics | in-memory state is per instance |
| Throughput | Netty event loops + virtual threads | request bodies are buffered |
| Portability | pure-Java core, JDK HTTP client | upstream is HTTP/1.1 only |
| Protocol coverage | H1/H2/H3 + generic gRPC | H3 relies on an incubator codec |

## 13. Related documents

* Algorithms and transport internals: [DESIGN.md](DESIGN.md)
* Headers, admin API, metrics: [API.md](API.md)
* Runbook and tuning: [OPERATIONS.md](OPERATIONS.md)
* Decisions and their rationale: [DECISIONS.md](DECISIONS.md)
