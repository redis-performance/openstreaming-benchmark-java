# Local TLS validation — 2026-12-08

No published release or release-JDK selection was present in the repository when inspected. Validation used the actual client path and toolchains below, rather than inferring runtime support from `source=17`.

* Client: Linux/aarch64 in local Docker; Temurin **25.0.5.1+2-LTS**, SunJSSE 25, `sun.security.ssl.SSLSocketFactoryImpl`; Jedis **4.4.3** and Redis Streams **0.3.0**, read from their jar metadata. Maven 3.9.9; Java compilation release 17. Separate Java 17 compilation/runtime checks used Temurin **17.0.21.1+2**.
* Server: unmodified Redis source commit **78432ed8e48aba009721a15a88ea8f5c9597b8e5**, reporting **8.9.241**, built with `BUILD_TLS=yes MALLOC=libc OPTIMIZATION=-O2`, GCC **13.3.0**. Build headers were OpenSSL 3.0.13; the actual linked runtime was **OpenSSL 3.5.6** from the local Redis 8.8.0 image. The independent final probe executable was OpenSSL **3.5.10**, linked to that same **3.5.6** library; executable and library versions were recorded separately.
* Fixture: fresh CA per fixture run, one identical RSA-2048/SHA256withRSA server certificate for both group endpoints; exact TLS 1.3 and `TLS_AES_128_GCM_SHA256`. Read-only `CONFIG GET` confirmed a single `X25519` group on port 6380 and a single `X25519MLKEM768` group on port 6381. Independent OpenSSL verified handshakes succeeded for both, and opposite-group OpenSSL probes failed. The hybrid probe explicitly printed `Negotiated TLS1.3 group: X25519MLKEM768`.
* The stock local `redis:8.8.0` server was **not** accepted as a fixture: it rejected `tls-groups` as unresolved configuration. Its version and OpenSSL version were insufficient evidence of this setting's support.

## Results

The JDK 25 run passed **15 tests**: six unit tests and nine integration invocations, with zero failures/errors/skips. Integration coverage includes both positive groups; both group mismatch directions; unchanged Streams producer/consumer objects delivering and acknowledging after planned resets and CLIENT KILL; TLS version, suite, CA and hostname negatives; mTLS and reconnect; SNI/verified-name override; shared-session unknown classification; TCP refusal; plaintext/ordinary TLS; CLI worker pools, error exit and report redaction.

The CLI integration case issued 64 PINGs on two worker pools, reconnecting every eight operations: **8 full handshakes, 6 repeats**. The multi-group consumer CLI case checks **16 acknowledged operations, at least 16 full handshakes and at least 12 repeats**, including empty polls before the cooperative cutoff. Unit tests independently exercise empty/unfinished rows, failed-only buckets, sparse seconds, 60-second eviction, raw maximum, percentile minimum sample counts and separate reconnect percentiles.

A separate CLI smoke comparison used two workers, 200 total PINGs, reconnect interval 1, fresh SSLContext policy, the same certificate and one suite:

| Strict group | TLS successes / full | Resumed | Failed | Repeat attempts | p99.9 |
| --- | ---: | ---: | ---: | ---: | --- |
| X25519 | 200 / 200 | 0 | 0 | 198 | null (200 < 1,000) |
| X25519MLKEM768 | 200 / 200 | 0 | 0 | 198 | null (200 < 1,000) |

Both reports contained the same actual certificate fingerprint and negotiated suite/protocol. Neither mislabeled the requested group as an observed JSSE group. These are correctness checks, not statistically controlled performance results.

Java 17 compiled and packaged the project and passed the unit suite (integration tests are opt-in). Separate Java 17 CLI runs completed 20 plaintext PINGs and 20 ordinary verified TLS PINGs; the TLS case reported two successful observations with unknown session status. Strict group selection failed explicitly before connecting, identifying SunJSSE 17 as unsupported.

## Reproduction limits and review

The host had no JDK/Maven and the existing Docker disk was full. Tests were therefore run in task-owned Docker containers using tmpfs for source, Maven cache, fixture data and downloaded toolchains, without pruning unrelated images/volumes. The existing private Streams 0.3.0 dependency was built unchanged from its matching source revision `de6c516e2cb933dd8565c0346dfb852187cba8e2` and installed locally. No upstream repository was modified.

The checked-in fixture script and complete Maven tests ran in these containers. The new clean-build Dockerfile/one-command wrapper was syntax/review checked but **not run end-to-end** because pulling/building new image layers exceeded available Docker storage. It builds the same pinned Redis source with the distribution's OpenSSL headers/runtime; that clean-image path is an explicit remaining reproduction limitation. Public local evidence and Surefire results were exported under ignored `target/tls-evidence/`; no private fixture keys were exported there.

The feature received a local code/diff review covering every client construction path, reconnection instrumentation, certificate/identity verification, error accounting, sample math, default options, dependency metadata, credential omission and bounded interval memory. This was a self-review, not an independent maintainer approval. Human review remains required; the PR is draft.

Known runtime limits: negotiated group and shared-policy TLS 1.3 resumption are unavailable via public JSSE; full-policy classification is established by fresh contexts. Server crypto versions require external evidence. Only the single-endpoint pool path is tested, not Cluster/Sentinel discovery or a real proxy/Enterprise deployment. Reports are emitted on normal completion and caught worker failure; abrupt JVM/process termination does not guarantee a final report. The final bucket window is bounded to 60 seconds; there is no live TLS bucket stream or compressed HDR export. Legacy request distribution and producer retention/length argument order are explicitly documented rather than silently changed.
