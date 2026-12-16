package io.javahook.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;

/**
 * HMAC-SHA256 webhook signing.
 *
 * <p>Signature input is {@code "<timestamp>.<raw-body>"} where timestamp is epoch seconds.
 * Sent as headers {@code X-Timestamp} and {@code X-Signature: v1=<hex>}. Receivers should
 * reject timestamps older than a few minutes (replay window) and compare in constant time.
 */
public final class HmacSigner {
    private HmacSigner() {}

    public static String sign(String secret, long timestampEpochSeconds, byte[] body) {
        Mac mac;
        try {
            mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
        mac.update(Long.toString(timestampEpochSeconds).getBytes(StandardCharsets.UTF_8));
        mac.update((byte) '.');
        byte[] digest = mac.doFinal(body);
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16));
            hex.append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    public static boolean verify(String secret, long timestampEpochSeconds, byte[] body, String expectedHex) {
        if (expectedHex == null) return false;
        String actual = sign(secret, timestampEpochSeconds, body);
        return MessageDigest.isEqual(
                actual.getBytes(StandardCharsets.UTF_8),
                expectedHex.getBytes(StandardCharsets.UTF_8));
    }
}
