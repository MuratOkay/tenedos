# Architecture decision records

ADRs capture decisions that are expensive to reverse. Format: context, decision, consequences,
alternatives considered. Status is `accepted` unless stated otherwise.

## ADR-001 — Pin Netty 4.1.122 for the data plane

**Context.** Spring Boot 4.2 manages Netty 4.2.x. The HTTP/3 incubator codec
(`netty-incubator-codec-http3:0.0.30.Final`) is compiled and tested against Netty 4.1.122.Final; its
QUIC native bindings and internal APIs are not guaranteed across the 4.1→4.2 boundary.

**Decision.** The parent POM overrides `netty.version` to `4.1.122.Final` for the whole build. The
control plane uses Tomcat, so Boot itself never needs Netty at runtime. gRPC uses
`grpc-netty-shaded`, which embeds an isolated Netty copy.

**Consequences.**

* HTTP/3 works with the codec's tested Netty version.
* We must track the incubator release notes before upgrading Netty.
* The pinning is visible and documented in the POM and in ARCHITECTURE.md.

**Alternatives.** Netty 4.2 with the incubator (untested, likely `NoSuchMethodError`); a different
QUIC stack (kwik/flupke) with a very different API and less community usage.

## ADR-002 — Separate the control plane (Tomcat) from the data plane (Netty)

**Context.** The proxy needs an admin API, Actuator and Micrometer. Serving those from the same
Netty event loops as proxied traffic would let an admin request or a metrics scrape interfere with
hot-path latency, and would make Spring's MVC autoconfiguration fight the custom Netty server.

**Decision.** `tenedos-server` runs Spring MVC on Tomcat for `/admin/**` and `/actuator/**` on a
separate port, and a raw Netty data plane on the proxy ports. The two share only the
`AdaptiveEngine` bean.

**Consequences.**

* Failure isolation and simpler threading reasoning.
* Two ports to secure; the admin port must be firewalled/authenticated.
* Two web stacks in one JVM (acceptable: Tomcat is not used for proxying).

**Alternatives.** WebFlux/Reactor Netty (couples proxy and control plane, and conflicts with the
Netty 4.1 pin); a separate admin process (operationally heavier).

## ADR-003 — Use the JDK HTTP client for upstream HTTP

**Context.** The proxy needs connection reuse, per-request timeouts, and streamed response bodies
without adding another HTTP stack. Netty is already present, but writing a pooled HTTP/1.1 client
with TLS and streaming is a large, error-prone surface.

**Decision.** Upstream HTTP calls use `java.net.http.HttpClient` (HTTP/1.1, virtual-thread executor,
`BodyHandlers.ofInputStream`, per-request timeout).

**Consequences.**

* Small, well-tested client with built-in pooling and timeouts.
* No HTTP/2 or HTTP/3 upstream; h2c upstream support is a roadmap item.
* Response streaming is backpressured by the virtual-thread pump, not by the JDK client.

**Alternatives.** Netty client (more code, more control, more bugs), Apache HttpClient (extra
dependency and thread model).

## ADR-004 — Generic gRPC proxy via `fallbackHandlerRegistry`

**Context.** A gRPC proxy could require protobuf schemas and generated stubs per service, or forward
opaque frames. The project must proxy arbitrary services without schema knowledge.

**Decision.** Register no services and use `ServerBuilder.fallbackHandlerRegistry`: any
`/service/method` becomes a `MethodDescriptor` with raw `InputStream` marshallers, bridged to a
pooled `ManagedChannel` with explicit flow control and deadline propagation.

**Consequences.**

* No protoc, no reflection, no per-service configuration.
* The proxy cannot inspect message contents (no per-message metrics/validation).
* Messages are copied into memory (see ADR-010) and bounded by `max-inbound-message-bytes`.

**Alternatives.** grpc-proxy style descriptor registries (needs schema), an Envoy sidecar (defeats
the purpose).

## ADR-005 — Aggregate request bodies before admission

**Context.** Streaming a request body upstream while admission decisions are still being made would
open connections for requests that may be shed, and complicates retries (a consumed stream cannot be
replayed).

**Decision.** Use Netty's `HttpObjectAggregator` (default 16 MiB) for H1/H2/H3 request streams;
response bodies stream. Retries reuse the buffered bytes.

**Consequences.**

* Simple, retry-safe, and shed requests never reach a backend.
* Large uploads are rejected/buffered; per-route limits and streaming are roadmap items.
* Memory per connection is bounded by `max-body-bytes`.

**Alternatives.** Full streaming (complex retry/shed semantics), disk spooling (latency, complexity).

## ADR-006 — One adaptive limiter per cluster, not per host

**Context.** Gradient2 controls concurrency from observed service time. Applying it per host would
protect a slow host but also penalise healthy hosts in the same cluster; applying it per cluster
keeps total work bounded.

**Decision.** The adaptive `ConcurrencyLimiter` is per cluster. Host fairness is handled by P2C with
EWMA tie-breaking and outlier ejection; per-host limiters are planned for 0.3.

**Consequences.**

* A single slow host is routed around rather than reducing overall capacity.
* If most hosts are slow, the cluster limit collapses and shedding protects the service.
* Heterogeneous fleets would benefit from the per-host variant (roadmap).

## ADR-007 — No retries for gRPC

**Context.** HTTP retries are safe only for idempotent requests. gRPC methods can be unary or
streaming, and a failed unary call may have executed on the server before the error was returned.

**Decision.** `ProxyRequest.grpc` marks requests non-idempotent; the retry policy therefore never
applies to gRPC. Shedding still applies, and clients can retry with their own policy.

**Consequences.**

* No retry amplification for mutating RPCs.
* Transient transport failures surface as `UNAVAILABLE` to the client.
* Future per-method idempotency metadata can relax this.

**Alternatives.** Assume unary = idempotent (unsafe), opt-in via metadata (deferred).

## ADR-008 — Commit a development PKCS#12 keystore

**Context.** HTTP/3 requires TLS 1.3 and the demo must work out of the box; generating certificates at
runtime needs BouncyCastle or internal JDK APIs and complicates QUIC.

**Decision.** Commit `tenedos-server/src/main/resources/tls/dev-keystore.p12` (alias `tenedos`,
password `changeit`, CN/SAN localhost) and document it as development-only. Production overrides
`tenedos.tls.*`.

**Consequences.**

* `scripts/run-demo.sh` works immediately with `curl -k`.
* The keystore is not a secret but must never be used outside development.
* Rotation requires a restart until 0.2.

**Alternatives.** Runtime self-signed generation (dependency/API churn), requiring users to generate
certs before first run (worse onboarding).

## ADR-009 — Configuration is static; runtime mutations are narrow

**Context.** Dynamic route/cluster reload is operationally desirable but introduces validation,
atomicity and concurrency problems in the hot path.

**Decision.** Routes, clusters, endpoints and limits are bound at startup and validated (unknown
cluster references fail fast). Runtime mutations are limited to force-limit, force-breaker,
eject/restore and mirror percentage.

**Consequences.**

* Predictable startup and no partially applied configuration.
* Adding/removing endpoints or routes needs a rolling restart.
* Roadmap 0.2 adds validated, atomic reload.

**Alternatives.** Watch a file/ConfigMap (deferred), xDS (deferred), JMX (not aligned with ops).

## ADR-010 — Copy gRPC messages before forwarding

**Context.** grpc-java only guarantees that a message `InputStream` is valid for the duration of the
listener callback. Passing it directly to the upstream `ClientCall` caused intermittent
`Failed executing read operation` errors under load.

**Decision.** `GrpcProxyCallHandler.buffer(message)` reads the message into a `ByteArrayInputStream`
before handing it to the other call; size is bounded by `max-inbound-message-bytes` (4 MiB).

**Consequences.**

* Correct under concurrent callbacks and retries.
* One copy per message (acceptable at 4 MiB bound); zero-copy would require grpc-java internals.

**Alternatives.** Retain the stream and hope the transport does not recycle (incorrect), use a
buffer pool (premature optimization).

## ADR-011 — `CircuitBreaker.Config` is a class, not a record

**Context.** The Oracle (NetBeans-based) Java language server crashes parsing this file with
`AssertionError: Method parameter without PARAMETER flag`, pointing at the nested record's compact
constructor. The crash aborts diagnostics for the workspace.

**Decision.** Keep the immutable nested `Config` as a `public static final class` with the same
constructor and accessor-style methods. The API used by the rest of the code is unchanged.

**Consequences.**

* The IDE parses the file; `equals/hashCode/toString` are not needed for config objects.
* Slightly more boilerplate in one class.
* Other records use compact constructors only for validation and are unaffected.

**Alternatives.** Convert every record to a class (churn), suppress diagnostics (hides real errors),
switch IDEs (not our call).

## ADR-012 — Record-based configuration with `@DefaultValue`

**Context.** The configuration surface is large (listeners, TLS, engine, clusters, endpoints,
routes). Mutable property classes would be hundreds of lines of getters/setters.

**Decision.** Bind `tenedos.*` to nested records annotated with `@DefaultValue`, with compact
constructors that null-check and normalize. Invalid combinations fail at startup.

**Consequences.**

* Compact, immutable configuration with defaults visible at the type.
* Binding behaves well with indexed YAML lists.
* Validation is centralized in the records and `CoreConfiguration`.
