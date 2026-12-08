package com.redis.tls;

import picocli.CommandLine.Option;
import java.nio.file.Path;

/** Opt-in TLS; plaintext and provider-default ordinary TLS remain available. */
public class TlsOptions {
    @Option(names = "--tls", description = "Use verified TLS and automatically measure real handshakes.")
    public boolean enabled;
    @Option(names = "--tls-protocols", description = "Exact protocol: TLSv1.3 (otherwise provider defaults).")
    public String protocol;
    @Option(names = "--tls-groups", description = "Strict single group: X25519 or X25519MLKEM768; requires SunJSSE JDK 25+ and --tls-protocols TLSv1.3.")
    public String group;
    @Option(names = "--tls-ciphersuite", description = "One exact TLS 1.3 cipher suite.")
    public String suite;
    @Option(names = "--tls-server-name", description = "DNS identity to verify and send as SNI (default: --server).")
    public String serverName;
    @Option(names = "--tls-cacert", description = "PEM CA bundle (otherwise JVM default trust store).")
    public Path ca;
    @Option(names = "--tls-session-policy", description = "shared (provider cache; resumption unobservable) or full (fresh SSLContext per connection).", defaultValue = "shared")
    public String sessionPolicy = "shared";
    @Option(names = "--print-percentiles", split = ",", description = "Handshake percentiles, suppressed when the upper tail has fewer than one observation.", defaultValue = "50,99,99.9")
    public double[] percentiles = {50, 99, 99.9};
    @Option(names = "--json-out-file", description = "Write TLS and workload report, including on connection failure.")
    public Path report;

    public void validate() {
        if (!enabled && (protocol != null || group != null || suite != null || ca != null || serverName != null || !sessionPolicy.equals("shared")))
            throw new IllegalArgumentException("TLS settings require --tls");
        if (protocol != null && !protocol.equals("TLSv1.3"))
            throw new IllegalArgumentException("--tls-protocols accepts only exact TLSv1.3");
        if (group != null && !group.equals("X25519") && !group.equals("X25519MLKEM768"))
            throw new IllegalArgumentException("--tls-groups requires one literal X25519 or X25519MLKEM768 (no fallback list)");
        if ((group != null || suite != null) && !"TLSv1.3".equals(protocol))
            throw new IllegalArgumentException("Group/suite control requires --tls-protocols TLSv1.3");
        if (!sessionPolicy.equals("shared") && !sessionPolicy.equals("full"))
            throw new IllegalArgumentException("--tls-session-policy must be shared or full");
        if (serverName != null) new javax.net.ssl.SNIHostName(serverName);
        if (percentiles.length == 0) throw new IllegalArgumentException("Empty percentile list");
        for (double p : percentiles)
            if (!Double.isFinite(p) || p <= 0 || p > 100)
                throw new IllegalArgumentException("Percentiles must be finite and in (0,100]");
    }
}
