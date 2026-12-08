package com.redis.tls;

import com.redis.*;
import com.redis.streams.*;
import com.redis.streams.command.serial.*;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import redis.clients.jedis.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Runs only against disposable fixtures from tests/tls/run.sh. */
@EnabledIfEnvironmentVariable(named = "TLS_TEST_HOST", matches = ".+")
class TlsIntegrationTest {
    private final String host = System.getenv("TLS_TEST_HOST");
    private final Path ca = Path.of(System.getenv().getOrDefault("TLS_TEST_CA", "/work/fixtures/ca.crt"));
    private TlsOptions options(String group) {
        TlsOptions o = new TlsOptions();
        o.enabled = true; o.ca = ca; o.protocol = "TLSv1.3"; o.group = group;
        o.suite = "TLS_AES_128_GCM_SHA256"; o.sessionPolicy = "full";
        return o;
    }
    private JedisPooled pool(TlsOptions o, HandshakeStats stats, int port) throws Exception {
        TlsRuntime runtime = new TlsRuntime(o, stats);
        return new JedisPooled(new GenericObjectPoolConfig<Connection>(), runtime.socketFactory(host, port, 2000),
                DefaultJedisClientConfig.builder().socketTimeoutMillis(2000).build());
    }
    private String text(Object value) { return new String((byte[]) value, java.nio.charset.StandardCharsets.UTF_8); }

    @ParameterizedTest @ValueSource(strings = {"X25519", "X25519MLKEM768"})
    void verifiedStrictGroupsStreamsAndRecovery(String group) throws Exception {
        int port = group.equals("X25519") ? 6380 : 6381;
        TlsOptions o = options(group);
        HandshakeStats stats = new HandshakeStats(o.percentiles);
        try (JedisPooled producerPool = pool(o, stats, port); JedisPooled consumerPool = pool(o, stats, port);
             JedisPooled admin = pool(o, new HandshakeStats(o.percentiles), port)) {
            // Independent, read-only server evidence: the endpoint actually restricts the single group.
            List<?> restriction = (List<?>) admin.sendCommand(Protocol.Command.CONFIG, "GET", "tls-groups");
            assertEquals(group, text(restriction.get(1)));
            List<?> protocol = (List<?>) admin.sendCommand(Protocol.Command.CONFIG, "GET", "tls-protocols");
            assertEquals("TLSv1.3", text(protocol.get(1)));
            List<?> suite = (List<?>) admin.sendCommand(Protocol.Command.CONFIG, "GET", "tls-ciphersuites");
            assertEquals(o.suite, text(suite.get(1)));
            String topic = "tls-test-" + UUID.randomUUID();
            TopicManager manager = TopicManager.createTopic(producerPool, topic);
            TopicProducer producer = new TopicProducer(producerPool, topic);
            ConsumerGroup consumer = new ConsumerGroup(consumerPool, topic, "test-group");
            for (int i = 0; i < 3; i++) {
                if (i == 1) { // Planned reconnect, retaining the actual Streams producer/consumer objects.
                    producerPool.getPool().clear(); consumerPool.getPool().clear();
                }
                if (i == 2) { // Unexpected server disconnect; broken resources must be replaced.
                    for (JedisPooled client : List.of(producerPool, consumerPool)) {
                        long id = (Long) client.sendCommand(Protocol.Command.CLIENT, "ID");
                        assertEquals(1L, admin.sendCommand(Protocol.Command.CLIENT, "KILL", "ID", Long.toString(id)));
                        try { client.ping(); } catch (redis.clients.jedis.exceptions.JedisConnectionException expected) { }
                        assertEquals("PONG", client.ping());
                    }
                }
                TopicEntryId id = producer.produce(Map.of("field", "payload-" + i));
                TopicEntry entry = consumer.consume("test-consumer");
                assertNotNull(entry);
                assertEquals(id.getStreamEntryId(), entry.getId().getStreamEntryId());
                assertTrue(consumer.acknowledge(new AckMessage(entry.getStreamName(), entry.getGroupName(), entry.getId().getStreamEntryId())));
                assertEquals(0, manager.getPendingEntryCount("test-group"));
            }
            Map<String, Object> report = stats.snapshot();
            assertTrue((Long) report.get("full") >= 6);
            assertTrue((Long) report.get("repeat_attempts") >= 4);
            assertEquals(0L, report.get("failed"));
            Map<?, ?> actual = (Map<?, ?>) report.get("first_connection");
            assertEquals("TLSv1.3", actual.get("protocol"));
            assertEquals(o.suite, actual.get("cipher_suite"));
            assertEquals("RSA", actual.get("certificate_public_key_algorithm"));
            assertEquals("unavailable", actual.get("group"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"X25519", "X25519MLKEM768"})
    void incompatibleGroupsFailWithNoSuccessfulSamples(String group) throws Exception {
        TlsOptions o = options(group);
        HandshakeStats stats = new HandshakeStats(o.percentiles);
        try (JedisPooled p = pool(o, stats, group.equals("X25519") ? 6381 : 6380)) {
            assertThrows(RuntimeException.class, p::ping);
        }
        assertEquals(0L, stats.snapshot().get("sample_count"));
        assertTrue((Long) stats.snapshot().get("failed") > 0);
    }

    @Test void trustHostnameProtocolSuiteTcpAndSessionPolicy() throws Exception {
        for (String invalid : List.of("trust", "protocol", "suite")) {
            TlsOptions o = options("X25519");
            if (invalid.equals("trust")) o.ca = null;
            if (invalid.equals("suite")) o.suite = "TLS_AES_256_GCM_SHA384";
            HandshakeStats stats = new HandshakeStats(o.percentiles);
            try (JedisPooled p = pool(o, stats, invalid.equals("protocol") ? 6382 : 6380)) {
                assertThrows(RuntimeException.class, p::ping);
            }
            assertTrue((Long) stats.snapshot().get("failed") > 0);
            assertEquals(0L, stats.snapshot().get("sample_count"));
        }
        TlsOptions o = options("X25519");
        HandshakeStats stats = new HandshakeStats(o.percentiles);
        // Bad-SAN fixture is trusted by this CA but names a different host.
        try (JedisPooled p = pool(o, stats, 6383)) { assertThrows(RuntimeException.class, p::ping); }
        assertTrue((Long) stats.snapshot().get("failed") > 0);
        stats = new HandshakeStats(o.percentiles);
        try (JedisPooled p = pool(o, stats, 6399)) { assertThrows(RuntimeException.class, p::ping); }
        assertEquals(0L, stats.snapshot().get("started"));
        assertTrue((Long) stats.snapshot().get("tcp_failures") > 0);
        o.sessionPolicy = "shared";
        stats = new HandshakeStats(o.percentiles);
        try (JedisPooled p = pool(o, stats, 6380)) {
            assertEquals("PONG", p.ping()); p.getPool().clear(); assertEquals("PONG", p.ping());
        }
        assertEquals(2L, stats.snapshot().get("unknown_session"));
        assertNull(stats.snapshot().get("resumed"));
    }

    @Test void cliPoolsReconnectCountsReportsAndFailures(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path report = dir.resolve("ping.json");
        List<String> base = new ArrayList<>(List.of("--tls", "--tls-protocols", "TLSv1.3", "--tls-groups", "X25519MLKEM768",
                "--tls-cacert", ca.toString(), "--tls-session-policy", "full", "--tls-ciphersuite", "TLS_AES_128_GCM_SHA256",
                "--server", host, "--port", "6381", "--timeout", "2000"));
        java.util.function.Function<List<String>, Integer> run = extra -> {
            List<String> args = new ArrayList<>(base); args.addAll(extra);
            return new picocli.CommandLine(new BenchmarkRunner()).execute(args.toArray(String[]::new));
        };
        assertEquals(0, run.apply(List.of("--mode", "ping", "-c", "2", "-n", "64", "--reconnect-interval", "8", "--json-out-file", report.toString())));
        com.fasterxml.jackson.databind.JsonNode json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(report.toFile());
        assertEquals(64, json.get("operations").asInt());
        assertEquals(8, json.at("/handshakes/full").asInt());
        assertEquals(6, json.at("/handshakes/repeat_attempts").asInt());
        assertTrue(json.at("/handshakes/percentiles_us/99.0").isNull());
        assertEquals(0, run.apply(List.of("--mode", "producer", "-c", "2", "-n", "8", "--topic-start", "120000", "--reconnect-interval", "1")));
        assertEquals(0, run.apply(List.of("--mode", "consumer", "-c", "2", "-n", "16", "--topic-start", "120000", "--consumer-groups-per-topic", "2",
                "--consumers-per-stream-min", "1", "--consumers-per-stream-max", "1", "--reconnect-interval", "1", "--json-out-file", report.toString())));
        json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(report.toFile());
        assertEquals(16, json.get("operations").asInt());
        assertTrue(json.at("/handshakes/full").asInt() >= 16);
        assertTrue(json.at("/handshakes/repeat_attempts").asInt() >= 12);
        assertNotEquals(0, run.apply(List.of("--mode", "ping", "-c", "1", "-n", "1", "--password", "redaction-test-secret", "--json-out-file", report.toString())));
        String failed = Files.readString(report);
        assertFalse(failed.contains("redaction-test-secret"));
        json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(failed);
        assertTrue(json.get("worker_failed").asBoolean());
        assertEquals(1, json.at("/handshakes/redis_errors").asInt());
    }

    @Test void explicitServerName() throws Exception {
        TlsOptions o = options("X25519"); o.serverName = "localhost";
        try (JedisPooled p = pool(o, new HandshakeStats(o.percentiles), 6380)) { assertEquals("PONG", p.ping()); }
        o.serverName = "wrong.invalid";
        try (JedisPooled p = pool(o, new HandshakeStats(o.percentiles), 6380)) { assertThrows(RuntimeException.class, p::ping); }
    }

    @Test void mutualTls() throws Exception {
        TlsOptions o = options("X25519MLKEM768");
        try (JedisPooled p = pool(o, new HandshakeStats(o.percentiles), 6384)) { assertThrows(RuntimeException.class, p::ping); }
        Map<String, String> saved = new HashMap<>();
        Map<String, String> properties = Map.of("javax.net.ssl.keyStore", ca.resolveSibling("client.p12").toString(),
                "javax.net.ssl.keyStorePassword", "test-only", "javax.net.ssl.keyStoreType", "PKCS12");
        properties.forEach((key, value) -> { saved.put(key, System.getProperty(key)); System.setProperty(key, value); });
        try (JedisPooled p = pool(o, new HandshakeStats(o.percentiles), 6384)) {
            assertEquals("PONG", p.ping()); p.getPool().clear(); assertEquals("PONG", p.ping());
        } finally {
            saved.forEach((key, value) -> { if (value == null) System.clearProperty(key); else System.setProperty(key, value); });
        }
    }

    @Test void plaintextAndOrdinaryTls() throws Exception {
        try (JedisPooled p = new JedisPooled(host, 6379)) { assertEquals("PONG", p.ping()); }
        TlsOptions o = new TlsOptions(); o.enabled = true; o.ca = ca;
        try (JedisPooled p = pool(o, new HandshakeStats(o.percentiles), 6380)) { assertEquals("PONG", p.ping()); }
    }
}
