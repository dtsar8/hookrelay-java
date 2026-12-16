package io.javahook;

import io.javahook.security.HmacSigner;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class HmacSignerTest {
    // Independently computed: HMAC_SHA256(key="supersecret", msg='1700000000.{"hello":"world"}')
    private static final String EXPECTED =
            "4a2a0d3d740dde2d33271037443102ac981b84ae44bbbd4ea5ec64ce5113a09a";

    @Test
    void knownVector() {
        byte[] body = "{\"hello\":\"world\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals(EXPECTED, HmacSigner.sign("supersecret", 1_700_000_000L, body));
    }

    @Test
    void verifyAcceptsValidAndRejectsTampered() {
        byte[] body = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        String sig = HmacSigner.sign("s3cr3t-value", 42L, body);
        assertTrue(HmacSigner.verify("s3cr3t-value", 42L, body, sig));
        assertFalse(HmacSigner.verify("s3cr3t-value", 42L,
                "{\"a\":2}".getBytes(StandardCharsets.UTF_8), sig));
        assertFalse(HmacSigner.verify("wrong-secret", 42L, body, sig));
        assertFalse(HmacSigner.verify("s3cr3t-value", 43L, body, sig));
        assertFalse(HmacSigner.verify("s3cr3t-value", 42L, body, null));
    }
}
