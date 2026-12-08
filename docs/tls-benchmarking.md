# Classical and hybrid TLS benchmarks

This implements the connection measurement model of [memtier 2.6.2](https://github.com/redis/memtier_benchmark/blob/2.6.2/README.md#measuring-classical-and-post-quantum-tls) for this repository's **JedisPooled / Redis Streams** workload. It is not a memtier command-line or JSON-schema clone. Plaintext remains the default. `--tls` alone uses the provider's ordinary protocol, cipher and session-cache defaults, with certificate-chain and hostname verification. Every TLS run automatically measures actual workload sockets, including replacement sockets.

## Runtime and supported paths

The existing source baseline is Java 17 and the actual Jedis dependency is 4.4.3. The repository has no published release or pinned release JDK; the new report records the compiler and running JDK separately. Compiler source/target settings do not establish group support. The TLS implementation uses the selected JSSE `SSLContext`, its `SSLSocketFactory`, and Jedis's custom `JedisSocketFactory` constructor. The same configuration reaches producer pools, consumer pools, PING pools, planned reconnects and replacement resources after disconnects. No parallel client or synthetic handshake probe is substituted for workload sockets.

| Runtime/provider | Ordinary verified TLS | Strict groups |
| --- | --- | --- |
| SunJSSE, Java 17 | Supported and tested | Rejected before connection |
| SunJSSE, JDK 25+ | Supported | Exact TLS 1.3 with a named group advertised by the installed provider; both groups tested on Temurin 25.0.5.1+2 |
| Other JSSE providers / older JDKs | Subject to provider capabilities | Explicitly rejected, even if they might implement a compatible API |

Strict mode uses the public [`SSLParameters.setNamedGroups`](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/javax/net/ssl/SSLParameters.html#setNamedGroups(java.lang.String%5B%5D)) API on **every** socket, with one literal group. Lists, unknown names, protocol ranges and group settings without exact TLS 1.3 are rejected. There is no global-property workaround or silent classical fallback. Actual support is established only when a verified handshake succeeds; a mismatch fails the run. The ordinary TLS path remains usable on JDK 17; reflection isolates the newer API from the Java 17 bytecode baseline.

Supported topology is one configured Redis endpoint: standalone Redis or an existing proxy/Enterprise endpoint presenting a single Redis interface. DNS names automatically supply SNI; `--tls-server-name` overrides both SNI and the verified DNS identity when connecting by another address. Multiple topics, producers per topic, consumer groups and consumers per stream all use this path. **OSS Cluster discovery, MOVED routing, Sentinel discovery, replica routing, and Unix sockets are not implemented by this runner.** This change does not add them. Proxy/Enterprise and failover deployments were not integration-tested; the local tests cover the actual single-endpoint pool path. If TLS terminates at a proxy, TLS metadata describes that proxy, while Redis INFO describes the backend.

## Read-only comparison on an existing endpoint

Use a runtime that advertises both groups through SunJSSE, such as Temurin 25.0.5.1+2. Temurin 25.0.4.1+1 on Linux ARM64 exposed X25519 only for this comparison. Set an existing endpoint that permits both groups and has a verified classical certificate. The commands below send only PING and a best-effort `INFO server`; they do not create topics or change configuration. Keep the host, certificate, suite, session policy, client count and workload fixed. Choose separate output files.

```sh
host=redis.example.com
port=6380
ca=/path/to/redis-ca.pem
jar=target/openstreaming-benchmark-java-1.0-SNAPSHOT-jar-with-dependencies.jar

for group in X25519 X25519MLKEM768; do
  java -jar "$jar" --mode ping -s "$host" -p "$port" -c 4 -n 4000 \
    --tls --tls-cacert "$ca" --tls-protocols TLSv1.3 --tls-groups "$group" \
    --tls-ciphersuite TLS_AES_128_GCM_SHA256 --tls-session-policy full \
    --reconnect-interval 1 --print-percentiles 50,99,99.9,99.99,100 \
    --json-out-file "$group-reconnect.json"
done
```

These runs produce 4,000 successful handshakes each if all operations succeed. Omitting `--reconnect-interval` keeps the four worker connections open and normally produces four handshake samples, regardless of command count. `-n` is the runner's total request budget, divided among PING workers (integer division); use a multiple of `-c`. Authentication uses the existing `--password` option. Reports exclude passwords and JVM arguments. For mTLS, configure the standard `javax.net.ssl.keyStore`, `javax.net.ssl.keyStoreType` and `javax.net.ssl.keyStorePassword` JVM properties; PKCS12 client authentication and reconnects are tested. Follow your normal secret-handling practice for JVM/CLI credentials. With no `--tls-cacert`, JSSE's standard trust-store configuration applies. No insecure verification bypass is provided.

For a DNS identity distinct from the dialed address, add `--tls-server-name redis.example.com`. The certificate must match that identity. TLS suites are explicitly constrained by `--tls-ciphersuite`; group comparisons should use the same single TLS 1.3 AEAD suite and compare certificate fingerprints in the reports.

The Streams modes **write data**. Use only a disposable or explicitly designated benchmark database, with a topic range reserved for this benchmark. Replace `--mode ping` with the existing producer/consumer arguments, and keep the TLS arguments identical for both processes. Consumers create groups and acknowledge entries. `--reconnect-interval N` clears each worker's idle pool after N logical operations, so the next operation opens a fresh socket; a consumer operation includes consume and acknowledgement (an empty poll still advances the reconnect interval). It does not reconnect between consume and acknowledgement.

Existing defaults and request distribution remain intact. In particular, the pre-existing producer argument-order issue is retained: effective maximum stream length is `--retention-time-secs` and effective retention seconds is `--max-stream-length`. Both requested and effective values are reported. Do not silently reinterpret these fields when comparing historical runs. Consumer iteration budgets remain per worker (`-n / -c`), with the original whole-run `-n` completion cutoff checked cooperatively between operations. Already active consumers finish their acknowledgement, so concurrent operations can overshoot that cutoff; reports record actual completed operations. Worker failures now cause a nonzero exit and pools close before the final report; failed production is not counted as successful throughput. Operations are not automatically replayed after an ambiguous Redis failure, to avoid duplicate publications. A broken pool can replace its socket, as tested, but a failed workload operation terminates that worker.

## Measurement and metadata semantics

* Timing is monotonic microseconds around `SSLSocket.startHandshake()`, after TCP connect, socket/context creation and parameter configuration, before AUTH, Redis commands or pool checkout returns. Full context creation is excluded from handshake time but included in end-to-end workload time. There is no per-command TLS histogram update. Failure classification distinguishes TCP/DNS connect failures, TLS handshake failures, other connection errors (including command I/O), and Redis/workload errors. Failed TLS attempts do not contribute latency samples. An error after JSSE reports handshake completion is a connection/Redis error, not retroactively a failed handshake.
* `--tls-session-policy full` creates a fresh `SSLContext` for every socket, without any cached sessions. All successful handshakes are provably full and resumed is zero. This adds context creation overhead outside the timed handshake. Default `shared` permits provider session caching, shared across the run's pools. JSSE's public TLS 1.3 session API does **not** expose resumption status: those successes increment `unknown_session`, `full` counts only proven full handshakes, and `resumed` is `null` when unknown successes exist. Session IDs, duration and ticket reception are not used to guess resumption. No forced-resumption mode is claimed.
* The first successful connection records **actual** protocol, suite, peer identity, certificate public-key/signature algorithms and SHA-256 fingerprint. The negotiated group is explicitly `unavailable`, because public JSSE does not expose it. Requested groups are separate; an offer is never labeled an observed selection. Runtime Java/vendor/VM/architecture, provider and socket factory, registered crypto providers, filtered build JDK information, dependency versions, workload parameters and session policy are recorded. Redis version/build/OS/compiler come from best-effort read-only INFO; server crypto-library version cannot be obtained there and is marked unavailable. No provider version or Redis version is invented from the requested settings.
* Whole-run `sample_count`, `full`, `unknown_session`, `resumed`, `failed`, `started`, and `unfinished` are separate. Raw `max_us` is exact at microsecond resolution, or null without successes. Percentiles use three-significant-digit HDR histograms; p100 can differ from raw max because of histogram rounding. For percentile p < 100, a value appears only when `n * (100-p)/100 >= 1`. Thus p99 needs 100 observations and p99.9 needs 1,000. A requested p100 needs one. Unsupported tails are JSON null. This rule uses each row's own sample count, including reconnect-only rows.
* One-second buckets use completion time relative to the run's monotonic clock. Only seconds with TLS outcomes exist, including failed-only seconds; no idle rows are fabricated. The last 60 seconds ending at the latest outcome are retained, with an `earlier_outcomes` count for discarded rows. Aggregates cover the entire run. Each row has counts and `reconnect_latency`. A repeat means another TLS attempt by the **same worker pool's socket factory**, including additional pool resources, not necessarily the same TCP connection or a resumed session. TCP failures never count as TLS attempts or repeats. Reporting is final JSON/stdout, not memtier's live interval stream. There is no compressed HDR export.

Record independent group and server-build evidence beside production reports. If allowed, use read-only `CONFIG GET tls-groups tls-protocols tls-ciphersuites` on the actual TLS endpoint; only a nonempty **single-group** restriction constitutes selection evidence. An absent/empty setting or a multi-group list is insufficient. Otherwise obtain handshake capture or terminator instrumentation from the operator. This runner does not accept an unchecked claim of server restriction as a substitute for client group controls. For a strict client offer, a verified successful full handshake plus an independently confirmed single-group endpoint supports the intended comparison; the JSON group field still remains unavailable.

The pinned fixture tests provide independent OpenSSL positive and mismatch handshakes and read-back of each server restriction. A server version label alone is insufficient: the local Redis 8.8.0 image rejected `tls-groups`, so tests build unmodified upstream revision `78432ed8e48aba009721a15a88ea8f5c9597b8e5` (the commit adding that option). This is test infrastructure, not an instruction to reconfigure an existing server.

## Reproducing tests locally

The existing `com.redis.streams:redis-streams-java:0.3.0` dependency is not on Maven Central. Supply the same locally installed 0.3.0 jar already required by this project. The Docker harness installs it into a disposable Maven repository, builds the pinned Redis revision with TLS, generates a fresh CA and RSA server/client certificates for each run, and destroys its containers on exit. It publishes no host ports and uses no cloud resources.

```sh
STREAMS_JAR=/path/to/redis-streams-java-0.3.0.jar tests/tls/run.sh
# Unit tests and Java 17 source/runtime compatibility (using your local dependency):
mvn test
```

Docker must have enough space to build the fixture and pull the Maven JDK 25 image. The harness writes public evidence and test results under ignored `target/tls-evidence/`; it does not export private keys. Both group positives, both mismatch directions, delivery/ACK after pool reset and CLIENT KILL, TLS 1.2 rejection, suite mismatch, CA/hostname failures, mTLS, plaintext/ordinary TLS, TCP refusal, shared-session unknowns, CLI producer/consumer pools, reconnect counts, failure exit/reporting, secret redaction, percentile thresholds and sparse-window accounting are covered. Integration tests require `TLS_TEST_HOST` and are skipped in ordinary `mvn test`; do not point them at a real database because they create topics and kill their own connections.

Validation performed for this change is recorded in [TLS validation](tls-validation.md). Local timing values establish instrumentation correctness, not a performance claim about hybrid versus classical TLS.
