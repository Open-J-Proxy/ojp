# Post-quantum TLS between OJP and its clients

**Status:** analysis and proposal, not an implemented feature.

**Reviewed:** 24 December 2026.

## Recommendation

Add **TLS 1.3 hybrid key exchange using `X25519MLKEM768`** to the existing gRPC transport, without changing the protobuf contract. First make verified TLS/mTLS available to every client, then test hybrid negotiation with the actual libraries shipped by each client. Offer an opt-in compatibility mode that prefers hybrid and permits classical TLS, followed by a separately configured **strict mode** that rejects non-hybrid connections. Do not call compatibility mode "post-quantum required".

The hybrid combines X25519 with ML-KEM-768 for key establishment. It is intended to protect recorded traffic against future quantum-capable decryption while retaining a classical component. It does **not** make today's server or client certificate signatures post-quantum; certificate validation, hostname verification, mTLS and key management remain necessary. Nor does it protect the separate OJP-server-to-database connection.

**Confidence: medium.** The current transport paths and Java/OpenSSL features are supported by the sources below. Actual negotiation, provider-specific enforcement and each distributed client binary have not been tested for this analysis; runtime version alone is not proof.

## Scope and trust boundaries

```
application -> OJP language client == gRPC / HTTP/2 / TLS 1.3 ==> OJP server
                                                                     |
                                                                     +-- JDBC --> database
```

The goal is the double-arrow hop, including health checks and all endpoints in multinode deployments. TLS terminates at the first TLS endpoint. If a load balancer or sidecar terminates it, the application-to-proxy and proxy-to-server legs are **separate** connections: independently secure and verify both. A hybrid front-end connection plus a plaintext back-end connection is not end-to-end hybrid TLS. TLS-terminating proxies may also replace the original client certificate identity; do not claim end-to-end mTLS without an independently designed and authenticated identity propagation mechanism.

## Current OJP implementation

| Component | Current path | Implication |
|---|---|---|
| Server | [`GrpcServer`](../../ojp-server/src/main/java/org/openjproxy/grpc/server/GrpcServer.java) uses `grpc-netty`; `ojp.server.tls.enabled` selects TLS. It builds a Netty SSL context from a keystore and optionally requires client certificates. | TLS is opt-in. The context does not explicitly select a TLS provider or named groups. |
| JDBC | [`GrpcChannelFactory`](../../ojp-grpc-commons/src/main/java/org/openjproxy/grpc/GrpcChannelFactory.java) uses plaintext unless client TLS is enabled; its secure path builds a Netty SSL context with truststore and optional client keystore. | Existing identity and trust configuration can be retained; it does not explicitly select a provider or groups. |
| Node | [`OjpClient.ts`](../../ojp-node-driver/src/client/OjpClient.ts) uses `@grpc/grpc-js`; plaintext is the default, with TLS roots and optional client identity available. | Enable verified TLS and test the actual Node/OpenSSL build and gRPC path. |
| Python | [`dbapi.py`](../../ojp-client-python-dbapi/src/ojp/dbapi.py) uses `grpcio`; supplying roots or a client certificate selects secure credentials, otherwise it uses plaintext. | The `grpcio` native build, not necessarily Python's `ssl` module, determines TLS capability. |
| C++ ODBC | [`ojp_odbc_driver.cpp`](../../ojp-client-cpp-odbc/src/ojp_odbc_driver.cpp) selects `grpc::SslCredentials` or insecure credentials; DSN options carry roots and optional identity. | Determine the TLS provider and version in each distributed gRPC build. |
| Go | [`client.go`](../../ojp-client-go-database-sql/client/client.go) currently supplies `insecure.NewCredentials()`. | Add TLS credentials and trust/identity configuration before hybrid can be used. |
| .NET | [`OjpConnection.cs`](../../ojp-client-dotnet-ado-net/src/Ojp.Client/OjpConnection.cs) currently constructs an `http://` gRPC address. | Add an HTTPS channel and platform-appropriate trust/identity configuration. |
| Ruby, PHP, Dart | Their [Ruby](../../ojp-client-ruby-dbi/lib/ojp/client.rb), [PHP](../../ojp-client-php-pdo/src/OjpConnection.php), and [Dart](../../ojp-client-dart-drift/lib/src/connection.dart) connections explicitly use insecure credentials. | Add verified TLS/mTLS first; determine the actual runtime and gRPC TLS implementation per package/platform. |

Existing options are described in the [security guide](../ebook/part3-chapter11-security.md) and [client specification](../multi-language-client-spec/CLIENT_SPEC.md). Database certificate placeholders in the configuration guide are for the **other** hop, not this gRPC connection.

The server Dockerfile uses a Temurin 25 build, including a slim jlink image and a full image; a floating `25` tag does not identify a particular JDK update. Record the actual image digest, `java -version`, included security modules, and provider. The project uses unshaded `grpc-netty`; do not assume it uses JSSE or a particular native library just because the application runs on Java 25. `GrpcSslContexts` selects a provider based on what is available. The [gRPC Java security guidance](https://github.com/grpc/grpc-java/security/policy) explains the distinction between JSSE and tcnative/native TLS.

## Implementation choices

### A. Direct TLS in OJP — preferred long-term

Keep the existing server and client TLS machinery and add a common transport policy, separately applied on each side:

| Proposed policy | Behavior |
|---|---|
| Existing/default | Preserve current behavior for compatibility; explicitly configure TLS in production. No PQ guarantee. |
| Prefer hybrid | Require verified TLS, enable TLS 1.3 and prefer `X25519MLKEM768` while retaining explicitly permitted classical groups/protocols. A successful connection may be classical. |
| Require hybrid | Require verified TLS 1.3 and the approved hybrid group for **every** connection; reject an unsupported provider, no common group, or inability to enforce the policy. Never retry as classical TLS or plaintext. |

These are proposed semantics, **not existing OJP configuration names**. Independently configure the server and each client; a strict endpoint must fail the handshake with a classical-only peer regardless of the other endpoint's setting. On the server, strict policy applies to all clients on that listener. Mixed deployments can use a separate listener/proxy endpoint with a distinct policy, subject to access controls.

For the first Java proof of concept, explicitly select Netty's JDK SSL provider on both server and JDBC paths and use a tested JDK build with JSSE hybrid TLS. Preserve gRPC's ALPN (`h2`), certificate validation and client-auth configuration. [JEP 527](https://openjdk.org/jeps/527) specifies JSSE support for hybrid groups and default preference for `X25519MLKEM768` in JDK 27; [BellSoft's companion migration guide](https://bell-sw.com/blog/post-quantum-cryptography-in-java-jdk-support-and-migration-paths/) reports its Liberica JDK 25.0.5 backport. Verify the exact vendor/update: Java 25 in general, or the presence of the ML-KEM API alone, is not sufficient. JDBC still supports Java 11, 17 and 21; do not raise its baseline. For builds without the required JSSE support, strict mode must fail explicitly; compatibility mode can remain available.

For a staging experiment **only when JSSE is the active provider**, a JVM-wide setting such as `-Djdk.tls.namedGroups=X25519MLKEM768,x25519,secp256r1` expresses hybrid preference on a supporting JDK. It changes other JSSE connections in that JVM too, does not enable OJP TLS, and has no reason to control a native Netty TLS provider. Unsupported group handling and effective protocol/group restrictions must be verified on the exact build. Do not ship this JVM-wide setting as the OJP policy: investigate a per-context/engine configuration or an explicitly isolated process, including compatibility with the Java 11 compile target and Netty APIs.

For strict mode, restrict both the protocol and groups at the actual provider before any gRPC traffic is accepted. Prove that resumption and reconnects cannot bypass the policy; if the provider cannot guarantee the required key exchange for resumed sessions, disable resumption in strict mode or fail closed. Disable 0-RTT for OJP RPCs: SQL operations need not be replay-safe. If a provider cannot express or attest the policy, report strict mode unsupported rather than accepting a successful TLS handshake as proof. Any optional post-handshake verification must occur before an RPC can send credentials or SQL.

Provider selection is a substantive operational change: benchmark JSSE versus existing native configurations, test all supported platforms, and log the selected provider and policy without logging secrets. A native provider is a possible alternative, but its exact packaged version, named-group controls, ALPN and enforcement must be demonstrated independently. No custom cryptographic implementation is needed.

### B. External TLS proxy — useful migration bridge

A tested HTTP/2-capable proxy/load balancer with hybrid TLS can terminate traffic in front of an unmodified server. It can cover unsupported server JDKs or providers, but does not add TLS capability to a plaintext-only client: that requires client changes or a local sidecar. A sidecar makes the application-to-sidecar hop a separate trust boundary. Secure both hops and restrict local access; a loopback connection is not equivalent to end-to-end TLS. Check streaming, ALPN `h2`, gRPC status/trailers, timeouts, health checks, client certificate identity and failover before using this route. Operational cost and extra termination points make it a bridge, not a substitute for direct client support.

## Language/runtime investigation matrix

These are starting points, **not a certification or guarantee**. The gRPC package, linked TLS provider, operating system, build options and peer must all be checked.

| Client | Candidate path and remaining work |
|---|---|
| Java | JSSE on JDK 27 or a vendor build with the JEP 527 backport, selected explicitly in Netty. Test both server and JDBC driver; preserve older-JDK compatibility. |
| Go | Add `credentials.NewTLS` with CA and optional client identity. [Go 1.24](https://go.dev/doc/go1.24) supports `X25519MLKEM768` with default curve preferences, subject to `GODEBUG=tlsmlkem=0` and Go's version-dependent defaults. Check the actual binary and explicit curve lists. Go defaults alone do not enforce strict mode. |
| Node | `grpc-js` uses Node's TLS stack. Official Node [22.20](https://nodejs.org/uk/blog/release/v22.20.0) and [24.5](https://nodejs.org/en/blog/release/v24.5.0) introduced OpenSSL 3.5 in their respective lines. Check `process.versions.openssl`, TLS settings and actual handshake; third-party builds may differ. Confirm a supported way to enforce strict groups in `grpc-js`, otherwise declare strict mode unavailable. |
| Python / C++ / Ruby / PHP | Inventory the actual gRPC native package and bundled or linked TLS implementation for each wheel, gem, extension or C++ build. Do not infer support from system OpenSSL or Python `ssl.OPENSSL_VERSION`. Add basic TLS to Ruby and PHP, then measure negotiated groups and determine whether strict policy is controllable. |
| .NET | Add HTTPS/TLS credentials to `Grpc.Net.Client`; establish the active platform TLS backend and its group configuration on Linux, Windows and macOS. Test each supported platform; do not assume a .NET version implies hybrid support or that .NET exposes a strict group setting. |
| Dart | Add secure gRPC channel credentials, trusted roots and client identity as supported by the actual Dart/gRPC package. Determine the engine's TLS provider and group controls per platform, then test; do not infer support from the OS version. |

OpenSSL's [3.5 documentation](https://docs.openssl.org/3.5/man3/SSL_CONF_cmd/) identifies `X25519MLKEM768` as first in its default TLS group list. That is relevant only where the actual TLS endpoint uses a compatible OpenSSL build and has not overridden its groups.

## Verification and release gates

1. **Inventory first:** for every supported artifact/platform record server and client versions, image digest, TLS provider/library, protocol and configured policy. Pin tested builds for release evidence. Ensure TLS is enabled and each certificate's CA and DNS/IP subject alternative name are verified; exercise trusted and rejected mTLS identities.
2. **Probe the real listener:** with an OpenSSL 3.5+ client and a test CA, replace the example values below with the actual hostname and port. Add `-cert` and `-key` when client authentication is required. The server certificate must contain that hostname.

   ```sh
   openssl version
   openssl s_client -connect ojp.example.test:1059 \
     -servername ojp.example.test -verify_hostname ojp.example.test \
     -verify_return_error -CAfile ca.pem -alpn h2 -tls1_3 \
     -groups X25519MLKEM768 </dev/null
   ```

   Require successful certificate verification, TLS 1.3, ALPN `h2`, and a **negotiated** `X25519MLKEM768` group (output wording varies by OpenSSL version). A ClientHello offer, cipher suite, or TLS 1.3 alone is not proof. For JSSE, `-Djavax.net.debug=ssl:handshake` can show the ServerHello key share; protect and promptly remove debug logs. This probe proves only the tested endpoint/leg, not an OJP client's actual handshake.
3. **Run real-client integration tests:** use the public API of each supported client against an actual OJP server and make a real query, including mTLS, health checking, reconnect and multinode/failover. Capture negotiated groups from the provider, TLS endpoint or a test-only handshake trace for each connection, not just an independent OpenSSL probe. For a proxy topology verify every TLS leg. Treat missing negotiation evidence as unknown, not a pass.
4. **Negative and compatibility tests:** hybrid-capable pair negotiates hybrid; classical-only peer succeeds in preference mode but fails in strict mode from either side; unsupported providers/settings fail explicitly; plaintext, wrong hostname, untrusted CA, missing/untrusted client certificate and TLS 1.2 are rejected where policy requires. Test strict reconnect and session resumption, no 0-RTT, TLS provider changes and certificate rotation. Ensure a client cannot silently downgrade after handshake failure.
5. **Operational gates:** measure handshake latency, CPU, memory, connection churn, larger handshake records, proxy/middlebox failures, and throughput using representative OJP workloads. Monitor TLS version, negotiated group, provider and policy at the TLS termination point where the stack exposes reliable data, plus handshake failures; never log keys, SQL or credentials. If group visibility is unavailable, state that explicitly. Roll out preference mode gradually, observe classical clients, then migrate to strict endpoints. Rollback may relax hybrid preference to classical **verified TLS** only with an explicit operator decision; strict policy must not downgrade automatically.

## Proposed work packages

1. Build a repeatable two-sided Java proof of concept and record provider, exact runtime, negotiated group, ALPN, mTLS and overhead. Compare JSSE and existing provider choices; decide how to enforce groups without unsafe JVM-wide side effects.
2. Implement opt-in OJP policies and fail-closed validation at the server and JDBC transport layer; keep existing defaults and Java baseline. Add targeted real-server tests and operational documentation.
3. Add verified TLS/mTLS to the currently plaintext-only Go, .NET, Ruby, PHP and Dart clients. Add support for policy only where their actual gRPC/TLS stack can enforce it; expose unsupported configurations as errors, not silent fallbacks.
4. Certify the Python, C++, Node and newly secured clients per artifact/platform using the matrix above. Record gaps and supported combinations; test optional proxy deployments separately.
5. After interoperability, performance and observability gates pass, offer staged strict-mode adoption. PQ certificate signatures and database-side TLS are separate future projects.

## Sources and limitation

- Requested [BellSoft article](https://bell-sw.com/blog/how-to-enable-and-verify-post-quantum-tls-x25519mlkem768-in-java/): its full text could not be retrieved in this environment (DNS lookup failed); its content has **not** been verified or summarized here. BellSoft's indexed [companion migration guide](https://bell-sw.com/blog/post-quantum-cryptography-in-java-jdk-support-and-migration-paths/) was consulted through search results instead.
- [JEP 527: Post-Quantum Hybrid Key Exchange for TLS 1.3](https://openjdk.org/jeps/527); [OpenJDK release note](https://bugs.openjdk.org/browse/JDK-8377391).
- [OpenSSL TLS group configuration](https://docs.openssl.org/3.5/man3/SSL_CONF_cmd/); [Go 1.24 release notes](https://go.dev/doc/go1.24); [gRPC Java TLS provider guidance](https://github.com/grpc/grpc-java/security/policy).
- Repository source and documentation links above describe the inspected `main` branch, not an interoperability test.
