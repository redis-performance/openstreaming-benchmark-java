package com.redis.tls;

import redis.clients.jedis.JedisSocketFactory;
import redis.clients.jedis.exceptions.JedisConnectionException;
import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** One run's trust configuration and session cache, shared by every workload pool. */
public final class TlsRuntime {
    private final TlsOptions options;
    private final HandshakeStats stats;
    private final TrustManager[] trust;
    private final KeyManager[] keys;
    private final SSLContext shared;

    public TlsRuntime(TlsOptions options, HandshakeStats stats) throws Exception {
        options.validate();
        this.options = options;
        this.stats = stats;
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        KeyStore store = null;
        if (options.ca != null) {
            store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            try (InputStream input = Files.newInputStream(options.ca)) {
                int i = 0;
                for (java.security.cert.Certificate cert : CertificateFactory.getInstance("X.509").generateCertificates(input))
                    store.setCertificateEntry("ca-" + i++, cert);
                if (i == 0) throw new IllegalArgumentException("CA bundle contains no certificates");
            }
        }
        tmf.init(store);
        trust = tmf.getTrustManagers();
        // Honor standard JVM client keystore properties for mTLS, without printing secrets.
        keys = clientKeys();
        shared = newContext();
        if (options.group != null && (!shared.getProvider().getName().equals("SunJSSE") || Runtime.version().feature() < 25))
            throw new IllegalArgumentException("Strict groups require SunJSSE on JDK 25+; actual: " + shared.getProvider() + " / " + Runtime.version());
        if (options.group != null) {
            String[] supported = (String[]) SSLParameters.class.getMethod("getNamedGroups").invoke(shared.getSupportedSSLParameters());
            if (supported == null || Arrays.stream(supported).noneMatch(options.group::equalsIgnoreCase))
                throw new IllegalArgumentException("TLS group " + options.group + " unavailable on " + shared.getProvider() + " / " + Runtime.version());
        }
        if (options.suite != null && !List.of(shared.getSupportedSSLParameters().getCipherSuites()).contains(options.suite))
            throw new IllegalArgumentException("Unsupported TLS cipher suite: " + options.suite);
        // Validate parameters before any worker starts. Support still requires a real handshake.
        parameters(shared.getDefaultSSLParameters());
    }

    private static KeyManager[] clientKeys() throws Exception {
        String path = System.getProperty("javax.net.ssl.keyStore");
        if (path == null) return null;
        char[] password = System.getProperty("javax.net.ssl.keyStorePassword", "").toCharArray();
        try {
            KeyStore store = KeyStore.getInstance(System.getProperty("javax.net.ssl.keyStoreType", KeyStore.getDefaultType()));
            try (InputStream input = Files.newInputStream(java.nio.file.Path.of(path))) { store.load(input, password); }
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store, password);
            return factory.getKeyManagers();
        } finally { Arrays.fill(password, '\0'); }
    }

    private SSLContext newContext() throws GeneralSecurityException {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys, trust, null);
        return context;
    }

    private SSLParameters parameters(SSLParameters p) throws ReflectiveOperationException {
        p.setEndpointIdentificationAlgorithm("HTTPS");
        if (options.protocol != null) p.setProtocols(new String[]{options.protocol});
        if (options.suite != null) p.setCipherSuites(new String[]{options.suite});
        if (options.group != null) {
            // Reflect only to retain Java 17 plaintext/ordinary TLS compatibility.
            SSLParameters.class.getMethod("setNamedGroups", String[].class)
                    .invoke(p, (Object) new String[]{options.group});
        }
        return p;
    }

    public Map<String, Object> metadata() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("provider", shared.getProvider().getName() + " " + shared.getProvider().getVersionStr());
        m.put("socket_factory", shared.getSocketFactory().getClass().getName());
        m.put("registered_crypto_providers", Arrays.stream(Security.getProviders()).map(p -> p.getName() + " " + p.getVersionStr()).toList());
        m.put("requested_protocol", options.protocol);
        m.put("requested_group", options.group);
        m.put("requested_suite", options.suite);
        m.put("session_policy", options.sessionPolicy);
        m.put("requested_server_name", options.serverName);
        m.put("group_control", options.group == null ? "provider defaults" : "SSLParameters.setNamedGroups: single strict offer on every socket");
        m.put("resumption_observability", "unavailable via public JSSE API; full policy uses a fresh context with no prior sessions");
        m.put("trust", options.ca == null ? "JVM default trust store" : "explicit PEM CA bundle");
        m.put("hostname_verification", true);
        return m;
    }

    /** Marker prevents worker error accounting from counting a socket failure a second time. */
    public static final class MeasuredConnectionException extends JedisConnectionException {
        MeasuredConnectionException(String message, Throwable cause) { super(message, cause); }
    }

    public JedisSocketFactory socketFactory(String host, int port, int timeout) {
        AtomicLong attempts = new AtomicLong();
        return () -> {
            Socket tcp = new Socket();
            Socket socket = tcp;
            boolean tlsStarted = false, tlsComplete = false;
            boolean repeat = false;
            long start = 0;
            try {
                tcp.setReuseAddress(true);
                tcp.setKeepAlive(true);
                tcp.setTcpNoDelay(true);
                tcp.setSoLinger(true, 0);
                tcp.connect(new InetSocketAddress(host, port), timeout);
                tcp.setSoTimeout(timeout);
                SSLContext context = options.sessionPolicy.equals("full") ? newContext() : shared;
                String peerName = options.serverName == null ? host : options.serverName;
                SSLSocket ssl = (SSLSocket) context.getSocketFactory().createSocket(tcp, peerName, port, true);
                socket = ssl;
                ssl.setSSLParameters(parameters(ssl.getSSLParameters()));
                repeat = attempts.getAndIncrement() > 0;
                stats.started();
                tlsStarted = true;
                start = System.nanoTime();
                ssl.startHandshake(); // Never time getSession(), PING, pool checkout or a synthetic probe.
                long elapsed = System.nanoTime() - start;
                SSLSession session = ssl.getSession();
                if (options.protocol != null && !options.protocol.equals(session.getProtocol()))
                    throw new SSLHandshakeException("Negotiated protocol does not match exact request");
                if (options.suite != null && !options.suite.equals(session.getCipherSuite()))
                    throw new SSLHandshakeException("Negotiated suite does not match exact request");
                stats.outcome(true, options.sessionPolicy.equals("full"), repeat, elapsed);
                tlsComplete = true;
                X509Certificate cert = (X509Certificate) session.getPeerCertificates()[0];
                Map<String, Object> actual = new LinkedHashMap<>();
                actual.put("host", host);
                actual.put("verified_peer_name", peerName);
                actual.put("port", port);
                actual.put("protocol", session.getProtocol());
                actual.put("cipher_suite", session.getCipherSuite());
                actual.put("group", "unavailable");
                actual.put("group_evidence", "unavailable for this run; collect endpoint restriction or handshake evidence independently");
                actual.put("certificate_public_key_algorithm", cert.getPublicKey().getAlgorithm());
                actual.put("certificate_signature_algorithm", cert.getSigAlgName());
                actual.put("certificate_sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded())));
                stats.negotiated(actual);
                return ssl;
            } catch (Exception failure) {
                if (tlsStarted && !tlsComplete) stats.outcome(false, false, repeat, System.nanoTime() - start);
                else if (!tcp.isConnected()) stats.tcpFailure();
                else stats.connectionError();
                try { socket.close(); } catch (IOException ignored) { }
                throw new MeasuredConnectionException("Verified TLS connection failed for " + host + ":" + port, failure);
            }
        };
    }
}
