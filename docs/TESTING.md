# Testing

## 1. Strategy

The test strategy mirrors the architecture split:

```
        ┌────────────────────────────────────────────────────────────┐
        │ 14 end-to-end tests: real sockets, TLS, QUIC, gRPC          │
        │ (tenedos-server/src/test/.../it)                            │
        ├────────────────────────────────────────────────────────────┤
        │ 51 unit tests: deterministic engine algorithms              │
        │ (tenedos-core/src/test)                                     │
        └────────────────────────────────────────────────────────────┘
```

* **Core tests** exercise the algorithms with an injected `MutableClock` and no framework. They are
  fast (<1 s) and assert exact limits, states and transitions.
* **Integration tests** start the real Spring Boot application with randomized ports, real TLS and a
  real Netty/QUIC/gRPC client. They prove the wiring, not the math.
* The **demo + chaos script** is the manual/exploratory layer; it is reproducible and documented in
  [RESULTS.md](RESULTS.md).

Total: **65 tests**, building in ~40 s on 8 vCPU.

## 2. Determinism rules

1. Never use `Thread.sleep` for state transitions in core tests; advance `MutableClock` instead.
2. Seed randomness (`new Random(11)`) where selection matters; assert distributions statistically,
   not per-call (P2C is random by design).
3. Integration tests must wait for observable state (`Awaitility` on backend counters), never for
   wall-clock guesses.
4. Ports are allocated from free loopback ports (`Ports.freeTcp/freeUdp`), so tests can run in
   parallel with other processes.
5. Integration contexts are isolated: HTTP, gRPC and H3 each get their own property set and therefore
   their own Spring context.

## 3. Test matrix

| Suite | Tests | What it proves |
|---|---|---|
| `Gradient2LimiterTest` | 6 | limit growth under baseline RTT, backoff on drop, congestion shrink, bounds, priority ceiling |
| `AimdLimiterTest` | 2 | additive increase/multiplicative decrease, floor |
| `SlidingTimeWindowTest` | 3 | time-based eviction, capacity overwrite, invalid samples |
| `CircuitBreakerTest` | 6 | trip on failure rate, open rejection, half-open after timeout, close on successes, reopen on failure, stale-permit isolation, force open/close |
| `OutlierDetectorTest` | 7 | 5xx/gateway/local ejection, probe recovery, re-eject on probe failure, max-ejection cap, 4xx/429 immunity, counter reset |
| `LoadBalancersTest` | 6 | P2C prefers idle, weights, unknown-latency exploration, round-robin, least-response-time, random |
| `RouteTableTest` | 5 | longest prefix, host precedence, port/case normalization, prefix normalization, no match |
| `RetryBudgetTest` | 2 | initial reserve, refill, cap |
| `AdaptiveEngineTest` | 6 | 404, forward+release, cluster limit shed, low-priority shed, circuit open, no healthy endpoints |
| `AdaptiveEngineRetryAndPriorityTest` | 4 | retry host exclusion, max attempts, non-idempotent rejection, client-error rejection, high-priority overshoot |
| `AdaptiveEngineMirrorTest` | 4 | sampled mirroring, header suppression/force, disabled policy |
| `HttpTransportIntegrationTest` | 9 | H1, H2/ALPN, body relay, 404, mirroring to a shadow backend, 503 shed headers, retry exclusion, forced breaker, Prometheus output |
| `GrpcTransportIntegrationTest` | 3 | generic unary proxying without stubs, status/trailer propagation, `RESOURCE_EXHAUSTED` shedding |
| `Http3TransportIntegrationTest` | 2 | QUIC/H3 request success, routing 404 over UDP |

## 4. Running

```bash
mvn test                                   # everything
mvn -pl tenedos-core test                  # core only, <2 s
mvn -pl tenedos-server -am -Dtest=HttpTransportIntegrationTest test
mvn -pl tenedos-server -am -Dtest=GrpcTransportIntegrationTest#propagatesUpstreamStatusCodes test
scripts/check-packages.sh                  # package/folder/naming guard
```

Requires JDK 25 and Maven 3.9+. No Docker, no external services.

## 5. Integration harness

| Fixture | Purpose |
|---|---|
| `StubBackend` | JDK `HttpServer` with `/api/*` echo, `/slow?delayMs=`, `/failing` (503), `/health`, shadow counters |
| `TestGrpcBackend` | in-process grpc-java server with fast `Echo` and slow `SlowEcho` |
| `H3Client` | Netty QUIC client using the incubator codec and `Http3FrameToHttpObjectCodec` |
| `TestClients` | trust-all `HttpClient` for HTTP/1.1 and HTTP/2 against the self-signed dev cert |
| `Ports` | free TCP/UDP loopback port allocation |
| `MutableClock` | deterministic monotonic clock for core tests |

## 6. Coverage map

| Capability | Covered by |
|---|---|
| Gradient2/AIMD math | core limiter tests |
| Admission ordering and shed reasons | `AdaptiveEngine*` tests |
| Priority shaping | `AdaptiveEngineRetryAndPriorityTest` |
| Retry budget + host exclusion | `AdaptiveEngineRetryAndPriorityTest`, `HttpTransportIntegrationTest` |
| Mirror sampling and isolation | `AdaptiveEngineMirrorTest`, `HttpTransportIntegrationTest` |
| Breaker transitions | `CircuitBreakerTest`, `HttpTransportIntegrationTest` |
| Outlier ejection/probing | `OutlierDetectorTest` (+ chaos script for end-to-end) |
| H1/H2/TLS wiring | `HttpTransportIntegrationTest` |
| H3/QUIC wiring | `Http3TransportIntegrationTest` |
| gRPC forwarding/status | `GrpcTransportIntegrationTest` |
| Metrics endpoint | `HttpTransportIntegrationTest` |
| Admin force actions | `HttpTransportIntegrationTest` (breaker), chaos script (limit/eject) |

## 7. Known gaps

* No load/performance test in CI; use the chaos script and a load generator manually.
* No HTTP/3 browser interoperability test (only the Netty client).
* No multi-instance/cluster behaviour test (state is per process by design).
* gRPC streaming shapes are implemented but only unary is asserted end-to-end; add bidi tests when
  a client use case exists.
* Certificate rotation and graceful drain are roadmap items and therefore untested.

## 8. Adding a test

* Algorithm change → add a deterministic test in `tenedos-core` with `MutableClock`; assert both the
  transition and the invariants (limits within bounds, in-flight non-negative, permits released).
* Transport change → extend the relevant integration test with a real request; assert status,
  headers and body, not internal calls.
* New admin endpoint → add a test that exercises the HTTP surface and verifies the resulting snapshot.
* Flaky test policy: fix the synchronization, never add sleeps. Use Awaitility with a bounded timeout
  and a meaningful condition.
