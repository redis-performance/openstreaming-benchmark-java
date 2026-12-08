package com.redis;

import com.redis.tls.HandshakeStats;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.exceptions.JedisConnectionException;

/** Each worker owns its pool. Clearing idle connections forces the next operation to reconnect. */
final class WorkerConnections {
    private final long interval;
    private final HandshakeStats stats;
    WorkerConnections(long interval, HandshakeStats stats) { this.interval = interval; this.stats = stats; }
    void afterOperation(JedisPooled pool, long completed, long target) {
        if (interval > 0 && completed < target && completed % interval == 0) pool.getPool().clear();
    }
    void error(Throwable failure) {
        if (stats == null) return;
        boolean connection = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof com.redis.tls.TlsRuntime.MeasuredConnectionException) return;
            if (cause instanceof JedisConnectionException) connection = true;
        }
        if (connection) stats.connectionError(); else stats.redisError();
    }
}
