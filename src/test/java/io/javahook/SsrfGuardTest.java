package io.javahook;

import io.javahook.security.SsrfGuard;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;

class SsrfGuardTest {
    @Test
    void blocksPrivateLoopbackAndLinkLocal() throws Exception {
        assertTrue(SsrfGuard.isBlocked(InetAddress.getByName("127.0.0.1")));
        assertTrue(SsrfGuard.isBlocked(InetAddress.getByName("10.0.0.5")));
        assertTrue(SsrfGuard.isBlocked(InetAddress.getByName("172.16.0.1")));
        assertTrue(SsrfGuard.isBlocked(InetAddress.getByName("172.31.255.1")));
        assertTrue(SsrfGuard.isBlocked(InetAddress.getByName("192.168.1.1")));
        assertTrue(SsrfGuard.isBlocked(InetAddress.getByName("169.254.169.254")));
        assertTrue(SsrfGuard.isBlocked(InetAddress.getByName("100.64.0.1")));
        assertTrue(SsrfGuard.isBlocked(InetAddress.getByName("::1")));
        assertTrue(SsrfGuard.isBlocked(InetAddress.getByName("fd00::1")));
    }

    @Test
    void allowsPublicAddresses() throws Exception {
        assertFalse(SsrfGuard.isBlocked(InetAddress.getByName("8.8.8.8")));
        assertFalse(SsrfGuard.isBlocked(InetAddress.getByName("93.184.216.34")));
        assertFalse(SsrfGuard.isBlocked(InetAddress.getByName("172.32.0.1")));
    }

    @Test
    void urlValidation() {
        assertDoesNotThrow(() -> SsrfGuard.assertUrlAllowed("https://8.8.8.8/hook", false));
        assertThrows(ApiException.class, () -> SsrfGuard.assertUrlAllowed("http://127.0.0.1/hook", false));
        assertThrows(ApiException.class, () -> SsrfGuard.assertUrlAllowed("http://169.254.169.254/", false));
        assertThrows(ApiException.class, () -> SsrfGuard.assertUrlAllowed("ftp://8.8.8.8/hook", false));
        assertThrows(ApiException.class, () -> SsrfGuard.assertUrlAllowed("http:///no-host", false));
        // Opt-out is for local dev/tests only.
        assertDoesNotThrow(() -> SsrfGuard.assertUrlAllowed("http://127.0.0.1/hook", true));
    }
}
