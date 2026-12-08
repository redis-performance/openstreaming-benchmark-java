package com.redis.tls;

import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class HandshakeStatsTest {
    @SuppressWarnings("unchecked")
    @Test void sparseBucketsFailuresRepeatsAndSampleThresholds() {
        AtomicLong clock = new AtomicLong();
        HandshakeStats stats = new HandshakeStats(new double[]{50, 99, 99.9, 100}, clock::get);
        stats.tcpFailure();
        stats.started(); stats.outcome(false, false, false, 1_000);
        clock.set(5_000_000_000L);
        for (int i = 0; i < 100; i++) { stats.started(); stats.outcome(true, true, true, 123_456_000); }
        Map<String, Object> report = stats.snapshot();
        assertEquals(100L, report.get("sample_count"));
        assertEquals(123456L, report.get("max_us"));
        assertEquals(1L, report.get("failed"));
        assertEquals(0L, report.get("unfinished"));
        Map<String, Object> values = (Map<String, Object>) report.get("percentiles_us");
        assertNotNull(values.get("99.0")); assertNull(values.get("99.9"));
        Map<String, Object> intervals = (Map<String, Object>) report.get("intervals");
        assertEquals(2, ((List<?>) intervals.get("seconds")).size());
        clock.set(65_000_000_000L);
        stats.started(); stats.outcome(true, false, true, 9_000);
        report = stats.snapshot();
        assertNull(report.get("resumed"));
        assertEquals(1L, report.get("unknown_session"));
        intervals = (Map<String, Object>) report.get("intervals");
        assertEquals(101L, intervals.get("earlier_outcomes"));
        assertEquals(1, ((List<?>) intervals.get("seconds")).size());
    }

    @SuppressWarnings("unchecked")
    @Test void percentileBoundaryAndSeparateReconnectSamples() {
        HandshakeStats stats = new HandshakeStats(new double[]{99.9, 99.99});
        for (int i = 0; i < 1000; i++) { stats.started(); stats.outcome(true, true, i == 999, 1000); }
        Map<String, Object> report = stats.snapshot();
        Map<String, Object> p = (Map<String, Object>) report.get("percentiles_us");
        assertNotNull(p.get("99.9")); assertNull(p.get("99.99"));
        Map<String, Object> reconnect = (Map<String, Object>) report.get("reconnect_latency");
        assertEquals(1L, reconnect.get("sample_count"));
        assertNull(((Map<?, ?>) reconnect.get("percentiles_us")).get("99.9"));
    }

    @Test void emptyAndUnfinishedAreNotSuccessfulSamples() {
        HandshakeStats stats = new HandshakeStats(new double[]{50, 100});
        stats.started();
        Map<String, Object> report = stats.snapshot();
        assertEquals(1L, report.get("unfinished"));
        assertEquals(0L, report.get("sample_count"));
        assertNull(report.get("max_us"));
    }
}
