package io.javahook.security;

import io.javahook.ApiException;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/**
 * SSRF protection for webhook target URLs.
 *
 * <p>Rejects non-HTTP(S) schemes and any host that resolves to a loopback, private,
 * link-local (incl. cloud metadata 169.254.169.254), multicast or otherwise non-routable
 * address. Resolution failure fails closed. Local development / tests can opt out with
 * {@code ALLOW_PRIVATE_URLS=true}. Note: DNS is re-checked at delivery time too, but a
 * TOCTOU window between check and connect remains — pinning DNS is out of scope for MVP.
 */
public final class SsrfGuard {
    private SsrfGuard() {}

    /** Validates syntax and (unless disabled) reachability policy. Throws ApiException(422). */
    public static void assertUrlAllowed(String url, boolean allowPrivate) {
        URI uri = parseUri(url);
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw ApiException.unprocessable("endpoint url must use http or https scheme");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw ApiException.unprocessable("endpoint url must contain a host");
        }
        if (allowPrivate) return;
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw ApiException.unprocessable("endpoint host does not resolve: " + host);
        }
        for (InetAddress addr : addresses) {
            if (isBlocked(addr)) {
                throw ApiException.unprocessable(
                        "endpoint url resolves to a blocked private/reserved address: " + host);
            }
        }
    }

    /** Delivery-time check: returns null if allowed, otherwise a short error string. */
    public static String checkForDelivery(String url, boolean allowPrivate) {
        try {
            assertUrlAllowed(url, allowPrivate);
            return null;
        } catch (ApiException e) {
            return "ssrf_blocked: " + e.getMessage();
        }
    }

    static URI parseUri(String url) {
        if (url == null || url.isBlank()) {
            throw ApiException.unprocessable("endpoint url is required");
        }
        try {
            return URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            throw ApiException.unprocessable("endpoint url is not a valid URI: " + url);
        }
    }

    public static boolean isBlocked(InetAddress addr) {
        if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress() || addr.isMulticastAddress()
                || addr.isAnyLocalAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xFF, b1 = b[1] & 0xFF;
            if (b0 == 0) return true;                                   // 0.0.0.0/8 "this host"
            if (b0 == 100 && (b1 & 0xC0) == 0x40) return true;          // 100.64.0.0/10 CGNAT
            if (b0 == 192 && b1 == 0 && (b[2] & 0xFF) == 0) return true; // 192.0.0.0/24
            if (b0 == 198 && (b1 & 0xFE) == 18) return true;            // 198.18.0.0/15 benchmarking
            if (b0 >= 224) return true;                                 // multicast/reserved
            return false;
        }
        if (b.length == 16) {
            int b0 = b[0] & 0xFF, b1 = b[1] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) return true;                       // fc00::/7 unique local
            if (b0 == 0xFF) return true;                                // multicast
            if (b[0] == 0 && b[1] == 0 && b[2] == 0 && b[3] == 0 && b[4] == 0
                    && b[5] == 0 && b[6] == 0 && b[7] == 0 && b[8] == 0 && b[9] == 0
                    && b[10] == 0 && b[11] == 0) {
                int b12 = b[12] & 0xFF, b13 = b[13] & 0xFF;
                if (b12 == 127) return true;                            // ::127.0.0.0/104-ish loopback forms
                for (InetAddress a : mappedV4(b)) {
                    return isBlocked(a);
                }
            }
            return false;
        }
        return true; // unknown family: fail closed
    }

    private static List<InetAddress> mappedV4(byte[] b) {
        try {
            return List.of(InetAddress.getByAddress(new byte[]{b[12], b[13], b[14], b[15]}));
        } catch (UnknownHostException e) {
            return new ArrayList<>();
        }
    }
}
