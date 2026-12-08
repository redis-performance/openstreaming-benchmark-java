package com.redis;

import com.google.common.util.concurrent.RateLimiter;
import org.HdrHistogram.ConcurrentHistogram;
import org.apache.commons.math3.distribution.ZipfDistribution;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import picocli.CommandLine;
import picocli.CommandLine.Option;
import redis.clients.jedis.Connection;
import redis.clients.jedis.DefaultJedisClientConfig;
import com.redis.tls.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicReference;
import redis.clients.jedis.JedisPooled;


@CommandLine.Command(name = "openstreaming-benchmark-java", mixinStandardHelpOptions = true, version = "openstreaming benchmark Java 0.0.1")
public class BenchmarkRunner implements Runnable {

    @Option(names = {"-a", "--password"},
            description = "Redis password.")
    private String password = null;

    @Option(names = {"-s", "--server"},
            description = "Server hostname.", defaultValue = "localhost")
    private String hostname;
    @Option(names = {"-m", "--mode"},
            description = "Mode: producer, consumer, or read-only ping.", defaultValue = "producer")
    private String mode;

    @Option(names = {"-c", "--clients"},
            description = "Number of clients.", defaultValue = "50")
    private Integer clients;

    @Option(names = { "--topic-start"},
            description = "Topic start number.", defaultValue = "0")
    private Integer topicStart;


    @Option(names = { "--producers-per-topic"},
            description = "Producers per topic.", defaultValue = "1")
    private Integer producersPerTopic;

    @Option(names = {"--consumer-groups-per-topic"},
            description = "Consumers Groups per topic.", defaultValue = "1")
    private Integer consumerGroupsPerTopic;

    @Option(names = {"--consumers-per-stream-max"},
            description = "Consumers per stream.", defaultValue = "50")
    private Integer consumersPerStreamMax;

    @Option(names = {"--consumers-per-stream-min"},
            description = "Consumers per stream.", defaultValue = "10")
    private Integer consumersPerStreamMin;


    @Option(names = {"-d", "--datasize"},
            description = "Datasize in bytes.", defaultValue = "70")
    private Integer dataSize;

    @Option(names = {"-p", "--port"},
            description = "Number of clients.", defaultValue = "6379")
    private Integer port;

    @Option(names = {"--rps"},
            description = "Max rps. If 0 no limit is applied and the DB is stressed up to maximum.", defaultValue = "0")
    private Integer rps;

    @Option(names = {"--keyspace-len"},
            description = "Keyspace len.", defaultValue = "1")
    private Integer keyspaceLen;

    @Option(names = {"--timeout"},
            description = "Jedis Pool timeout in millis", defaultValue = "300000")
    private Integer timeout;

    @Option(names = {"-n", "--number-requests"},
            description = "Number of requests.", defaultValue = "1000000")
    private Long numberRequests;
    @Option(names = {"--seed"},
            description = "Random seed", defaultValue = "12345")
    private Integer seed;


    @Option(names = {"--retention-time-secs"},
            description = "Retention time secs", defaultValue = "3600")
    private Integer retentionTimeSecs;

    @Option(names = {"--max-stream-length"},
            description = "Retention time secs", defaultValue = "250000")
    private Integer maxStreamLength;


    @Option(names = "--verbose")
    private boolean verbose;

    @Option(names = "--zipfian")
    private boolean zipfian;

    public static void main(String[] args) {
        // By implementing Runnable or Callable, parsing, error handling and handling user
        // requests for usage help or version help can be done with one line of code.
        int exitCode = new CommandLine(new BenchmarkRunner()).execute(args);
        System.exit(exitCode);
    }

    @CommandLine.Mixin
    private TlsOptions tls = new TlsOptions();

    @Option(names = "--reconnect-interval", defaultValue = "0",
            description = "Reconnect each worker pool after N operations (0 keeps connections).")
    private long reconnectInterval;

    public void run() {
        tls.validate();
        if (!Set.of("producer", "consumer", "ping").contains(mode))
            throw new IllegalArgumentException("--mode must be producer, consumer or ping");
        if (clients <= 0 || producersPerTopic <= 0 || consumerGroupsPerTopic <= 0 || numberRequests <= 0
                || consumersPerStreamMin <= 0 || consumersPerStreamMax < consumersPerStreamMin
                || timeout <= 0 || reconnectInterval < 0 || rps < 0)
            throw new IllegalArgumentException("Invalid workload counts, timeout, rate or reconnect interval");
        long requestDivisor = mode.equals("producer") ? (long) clients * producersPerTopic : clients;
        if (numberRequests < requestDivisor)
            throw new IllegalArgumentException("Request budget must allow at least one operation per worker");
        HandshakeStats handshakes = tls.enabled ? new HandshakeStats(tls.percentiles) : null;
        TlsRuntime transport;
        try { transport = tls.enabled ? new TlsRuntime(tls, handshakes) : null; }
        catch (Exception e) { throw new IllegalArgumentException("Unsupported TLS configuration: " + e.getMessage(), e); }
        WorkerConnections lifecycle = new WorkerConnections(reconnectInterval, handshakes);
        ConcurrentHistogram histogram = new ConcurrentHistogram(900000000L, 3);
        List<Thread> workers = new ArrayList<>();
        List<JedisPooled> pools = new ArrayList<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("crypto_library", "unavailable via Redis INFO; record server/terminator build independently");
        long startTime = System.nanoTime();
        try {
            Random random = new Random(seed);
            ZipfDistribution zipf = rps > 0 ? new ZipfDistribution(rps, 1) : null;
            double totalAccRps = 0;
            for (int i = topicStart; i < clients + topicStart; i++) {
                int groups = mode.equals("consumer") ? consumerGroupsPerTopic : 1;
                for (int group = 0; group < groups; group++) {
                    int count = mode.equals("consumer") ? random.nextInt(consumersPerStreamMin, consumersPerStreamMax + 1)
                            : mode.equals("producer") ? producersPerTopic : 1;
                    for (int j = 0; j < count; j++) {
                        GenericObjectPoolConfig<Connection> config = new GenericObjectPoolConfig<>();
                        config.setMaxTotal(clients);
                        config.setMaxIdle(clients);
                        JedisPooled pool = transport == null
                                ? new JedisPooled(config, hostname, port, timeout, password)
                                : new JedisPooled(config, transport.socketFactory(hostname, port, timeout),
                                    DefaultJedisClientConfig.builder().password(password)
                                        .connectionTimeoutMillis(timeout).socketTimeoutMillis(timeout).build());
                        pools.add(pool);
                        long requests = numberRequests / (mode.equals("producer") ? (long) clients * producersPerTopic : clients);
                        double rate = (double) rps / ((long) clients * producersPerTopic);
                        if (rps > 0 && zipfian && mode.equals("producer")) {
                            rate = totalAccRps >= rps ? 1 : Math.max(1, zipf.sample());
                            totalAccRps += rate;
                        }
                        RateLimiter limiter = rps > 0 ? RateLimiter.create(rate) : null;
                        Runnable task;
                        if (mode.equals("producer")) {
                            ProducerThread producer = new ProducerThread(pool, requests, dataSize, "topic-" + i,
                                    retentionTimeSecs, maxStreamLength, histogram, verbose, limiter);
                            producer.setConnections(lifecycle);
                            task = producer;
                        } else if (mode.equals("consumer")) {
                            ConsumerThread consumer = new ConsumerThread(pool, requests, "topic-" + i,
                                    "consumer-group-" + group + ":topic-" + i, "", histogram, verbose, limiter);
                            consumer.setConnections(lifecycle);
                            consumer.setTotalRequestLimit(numberRequests);
                            task = consumer;
                        } else {
                            task = () -> {
                                for (long n = 0; n < requests; n++) {
                                    if (limiter != null) limiter.acquire();
                                    long before = System.nanoTime();
                                    pool.ping();
                                    histogram.recordValue((System.nanoTime() - before) / 1000);
                                    lifecycle.afterOperation(pool, n + 1, requests);
                                }
                            };
                        }
                        Thread worker = new Thread(() -> {
                            try { task.run(); }
                            catch (Throwable e) { lifecycle.error(e); failure.compareAndSet(null, e); }
                        }, mode + "-" + workers.size());
                        workers.add(worker);
                    }
                }
            }
            System.out.println("Starting benchmark in " + mode + " mode with " + workers.size() + " worker pools.");
            workers.forEach(Thread::start);
            while (workers.stream().anyMatch(Thread::isAlive)) {
                long count = histogram.getTotalCount();
                System.out.printf("Total requests %d; Client p50 (ms): %.3f p99 (ms): %.3f%n", count,
                        histogram.getValueAtPercentile(50) / 1000.0, histogram.getValueAtPercentile(99) / 1000.0);
                Thread.sleep(1000);
            }
            for (Thread worker : workers) worker.join();
            // Read-only metadata on an existing workload pool, after measurement. Never CONFIG SET.
            if (tls.enabled && failure.get() == null && !pools.isEmpty()) {
                try {
                    String info = new String((byte[]) pools.get(0).sendCommand(redis.clients.jedis.Protocol.Command.INFO, "server"), java.nio.charset.StandardCharsets.UTF_8);
                    for (String line : info.split("\r?\n")) {
                        int separator = line.indexOf(':');
                        if (separator > 0 && Set.of("redis_version", "redis_build_id", "redis_mode", "os", "arch_bits", "gcc_version").contains(line.substring(0, separator)))
                            server.put(line.substring(0, separator), line.substring(separator + 1));
                    }
                } catch (RuntimeException e) { server.put("info", "unavailable (INFO denied or connection failed)"); }
            }
            if (failure.get() != null) throw new IllegalStateException("Benchmark worker failed", failure.get());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Benchmark interrupted", e);
        } finally {
            pools.forEach(JedisPooled::close);
            double seconds = (System.nanoTime() - startTime) / 1e9;
            System.out.printf("Total Commands issued %d; Overall RPS: %.3f commands/sec%n", histogram.getTotalCount(), histogram.getTotalCount() / seconds);
            System.out.printf("Overall Client Latency (ms): p50 %.3f p95 %.3f p99 %.3f%n",
                    histogram.getValueAtPercentile(50) / 1000.0, histogram.getValueAtPercentile(95) / 1000.0, histogram.getValueAtPercentile(99) / 1000.0);
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("schema_version", 1);
            report.put("runtime", Map.of("java_version", System.getProperty("java.runtime.version"),
                    "java_vendor", System.getProperty("java.vendor"), "vm", System.getProperty("java.vm.name"),
                    "os", System.getProperty("os.name"), "architecture", System.getProperty("os.arch"),
                    "jedis", libraryVersion("redis.clients", "jedis"),
                    "redis_streams_java", libraryVersion("com.redis.streams", "redis-streams-java"), "source_target", "17"));
            Map<String, Object> workload = new LinkedHashMap<>();
            // Only declared non-secret workload options. Never serialize command line or JVM properties.
            for (java.lang.reflect.Field field : BenchmarkRunner.class.getDeclaredFields()) {
                if (field.isAnnotationPresent(Option.class) && !field.getName().equals("password")) {
                    try { workload.put(field.getName(), field.get(this)); }
                    catch (IllegalAccessException e) { throw new IllegalStateException(e); }
                }
            }
            // The legacy producer call order is retained for compatibility; expose effective values.
            if (mode.equals("producer")) {
                workload.put("effectiveMaxStreamLength", retentionTimeSecs);
                workload.put("effectiveRetentionTimeSeconds", maxStreamLength);
            }
            Properties build = new Properties();
            try (java.io.InputStream input = BenchmarkRunner.class.getResourceAsStream("/build-info.properties")) {
                if (input != null) build.load(input);
            } catch (java.io.IOException e) { build.setProperty("status", "unavailable"); }
            report.put("build", build);
            report.put("workload", workload);
            report.put("operations", histogram.getTotalCount());
            report.put("duration_seconds", seconds);
            report.put("worker_failed", failure.get() != null);
            if (transport != null) {
                report.put("tls", transport.metadata());
                report.put("server", server);
                report.put("handshakes", handshakes.snapshot());
            }
            try {
                ObjectMapper json = new ObjectMapper();
                if (tls.enabled) System.out.println("TLS report: " + json.writeValueAsString(report));
                if (tls.report != null) Files.writeString(tls.report, json.writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n");
            } catch (java.io.IOException e) { throw new IllegalStateException("Cannot write benchmark report", e); }
        }
    }
    private static String libraryVersion(String group, String artifact) {
        String resource = "/META-INF/maven/" + group + "/" + artifact + "/pom.properties";
        try (java.io.InputStream input = BenchmarkRunner.class.getResourceAsStream(resource)) {
            if (input == null) return "unavailable";
            Properties properties = new Properties();
            properties.load(input);
            return properties.getProperty("version", "unavailable");
        } catch (java.io.IOException e) { return "unavailable"; }
    }

}
