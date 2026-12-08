package com.redis.tls;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TlsOptionsTest {
    @Test void rejectInvalidAndAmbiguousControls() {
        TlsOptions o = new TlsOptions();
        o.group = "X25519";
        assertThrows(IllegalArgumentException.class, o::validate);
        o.enabled = true;
        assertThrows(IllegalArgumentException.class, o::validate);
        o.protocol = "TLSv1.3";
        assertDoesNotThrow(o::validate);
        o.group = "X25519:X25519MLKEM768";
        assertThrows(IllegalArgumentException.class, o::validate);
        o.group = "X25519MLKEM768";
        o.percentiles = new double[]{Double.NaN};
        assertThrows(IllegalArgumentException.class, o::validate);
        o.percentiles = new double[]{101};
        assertThrows(IllegalArgumentException.class, o::validate);
    }
    @Test void invalidProtocolSuiteAndSessionPolicyFailExplicitly() {
        TlsOptions o = new TlsOptions(); o.enabled = true; o.protocol = "TLSv1.2";
        assertThrows(IllegalArgumentException.class, o::validate);
        o.protocol = "TLSv1.3"; o.sessionPolicy = "resumed";
        assertThrows(IllegalArgumentException.class, o::validate);
        o.sessionPolicy = "full"; o.suite = "NOT_A_CIPHER";
        assertThrows(IllegalArgumentException.class, () -> new TlsRuntime(o, new HandshakeStats(o.percentiles)));
    }
    @Test void unsupportedJdkFailsBeforeConnecting() {
        if (Runtime.version().feature() >= 25) return;
        TlsOptions o = new TlsOptions(); o.enabled = true; o.protocol = "TLSv1.3"; o.group = "X25519";
        assertThrows(IllegalArgumentException.class, () -> new TlsRuntime(o, new HandshakeStats(o.percentiles)));
    }
}
