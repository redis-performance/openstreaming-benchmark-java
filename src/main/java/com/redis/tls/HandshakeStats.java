package com.redis.tls;

import org.HdrHistogram.Histogram;
import java.util.*;
import java.util.function.LongSupplier;

/** Connection-only instrumentation. No work on the Redis command hot path. */
public final class HandshakeStats {
    private final LongSupplier clock;
    private final long origin;
    private final double[] percentiles;
    private final Row total = new Row();
    private final NavigableMap<Long, Row> seconds = new TreeMap<>();
    private long started, tcpFailures, redisErrors, connectionErrors, outsideWindow;
    private Map<String, Object> firstConnection;

    public HandshakeStats(double[] percentiles) { this(percentiles, System::nanoTime); }
    HandshakeStats(double[] percentiles, LongSupplier clock) {
        this.percentiles = percentiles.clone();
        this.clock = clock;
        origin = clock.getAsLong();
    }
    public synchronized void started() { started++; }
    public synchronized void tcpFailure() { tcpFailures++; }
    public synchronized void redisError() { redisErrors++; }
    public synchronized void connectionError() { connectionErrors++; }
    public synchronized void negotiated(Map<String, Object> connection) {
        if (firstConnection == null) firstConnection = new LinkedHashMap<>(connection);
    }
    public synchronized void outcome(boolean success, boolean full, boolean repeat, long nanos) {
        long second = Math.max(0, (clock.getAsLong() - origin) / 1_000_000_000L);
        while (!seconds.isEmpty() && seconds.firstKey() < second - 59)
            outsideWindow += seconds.pollFirstEntry().getValue().outcomes();
        total.record(success, full, repeat, nanos / 1000);
        seconds.computeIfAbsent(second, ignored -> new Row()).record(success, full, repeat, nanos / 1000);
    }
    public synchronized Map<String, Object> snapshot() {
        Map<String, Object> result = total.json(percentiles);
        result.put("started", started);
        result.put("unfinished", started - total.outcomes());
        result.put("tcp_failures", tcpFailures);
        result.put("redis_errors", redisErrors);
        result.put("connection_errors", connectionErrors);
        result.put("first_connection", firstConnection);
        List<Map<String, Object>> buckets = new ArrayList<>();
        seconds.forEach((second, row) -> {
            Map<String, Object> value = row.json(percentiles);
            value.put("elapsed_second", second);
            buckets.add(value);
        });
        result.put("intervals", Map.of("window_seconds", 60, "earlier_outcomes", outsideWindow, "seconds", buckets));
        return result;
    }
    private static final class Latency {
        // Allocated only for rows with successful outcomes. Fixed precision, auto range.
        private Histogram histogram;
        private long max;
        void record(long us) {
            if (histogram == null) { histogram = new Histogram(3); histogram.setAutoResize(true); }
            histogram.recordValue(us);
            max = Math.max(max, us);
        }
        Map<String, Object> json(double[] percentiles) {
            Map<String, Object> result = new LinkedHashMap<>();
            long n = histogram == null ? 0 : histogram.getTotalCount();
            result.put("sample_count", n);
            result.put("max_us", n == 0 ? null : max);
            Map<String, Object> values = new LinkedHashMap<>();
            for (double p : percentiles) {
                // Floating point tolerance at boundaries such as p99.9 / 1000 samples.
                boolean enough = n > 0 && (p == 100 || n * (100 - p) / 100 >= 1 - 1e-9);
                values.put(Double.toString(p), enough ? histogram.getValueAtPercentile(p) : null);
            }
            result.put("percentiles_us", values);
            return result;
        }
    }
    private static final class Row {
        long full, unknown, failed, repeats;
        final Latency latency = new Latency(), reconnect = new Latency();
        long outcomes() { return full + unknown + failed; }
        void record(boolean success, boolean isFull, boolean repeat, long us) {
            if (repeat) repeats++;
            if (!success) { failed++; return; }
            if (isFull) full++; else unknown++;
            latency.record(us);
            if (repeat) reconnect.record(us);
        }
        Map<String, Object> json(double[] percentiles) {
            Map<String, Object> result = latency.json(percentiles);
            result.put("full", full);
            // JSSE does not expose TLS 1.3 session reuse. Never infer it from session IDs.
            result.put("resumed", unknown == 0 ? 0L : null);
            result.put("unknown_session", unknown);
            result.put("failed", failed);
            result.put("repeat_attempts", repeats);
            result.put("reconnect_latency", reconnect.json(percentiles));
            return result;
        }
    }
}
