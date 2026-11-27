package co.kuznetsov.mailkick.jmap.trust;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;

/**
 * Network egress policy for the domain trust probes.
 *
 * <p>Tailscale assigns IPv4 addresses from the shared CGNAT range
 * {@code 100.64.0.0/10} and IPv6 addresses from the ULA range
 * {@code fd7a:115c:a1e0::/48}. Both are rejected, along with loopback,
 * link-local, private, multicast, and other non-global addresses.</p>
 */
final class NetworkPolicy {

    private static final int BYTE_MASK = 0xff;
    private static final int IPV4_LENGTH = 4;
    private static final int IPV6_LENGTH = 16;

    private static final int IPV4_RESERVED_FIRST = 240;
    private static final int IPV4_BENCHMARK_FIRST = 198;
    private static final int IPV4_BENCHMARK_SECOND_LOW = 18;
    private static final int IPV4_BENCHMARK_SECOND_HIGH = 19;

    private static final int TAILSCALE_IPV4_FIRST = 100;
    private static final int TAILSCALE_IPV4_SECOND_MIN = 64;
    private static final int TAILSCALE_IPV4_SECOND_MAX = 127;

    private static final int IPV6_GLOBAL_UNICAST_MASK = 0xe0;
    private static final int IPV6_GLOBAL_UNICAST_PREFIX = 0x20;

    private NetworkPolicy() {
    }

    /**
     * Returns whether every address the host resolves to is safe to probe.
     * A host that does not resolve is allowed; the normal scoring path
     * reports it as "domain does not resolve".
     */
    static boolean resolvesOnlyToPublicAddresses(String host) {
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            for (InetAddress address : addresses) {
                if (!isPublicAddress(address)) {
                    return false;
                }
            }
            return true;
        } catch (UnknownHostException e) {
            return true;
        }
    }

    /**
     * Resolves a host and returns only public addresses, failing closed if
     * any resolved address is non-public.
     */
    static List<InetAddress> resolvePublicAddresses(String host)
        throws UnknownHostException {
        InetAddress[] addresses = InetAddress.getAllByName(host);
        if (addresses.length == 0) {
            throw new UnknownHostException("No addresses for " + host);
        }
        List<InetAddress> publicAddresses = new ArrayList<>(addresses.length);
        for (InetAddress address : addresses) {
            if (!isPublicAddress(address)) {
                throw new UnknownHostException(
                    "Blocked non-public address for " + host
                );
            }
            publicAddresses.add(address);
        }
        return publicAddresses;
    }

    /**
     * OkHttp DNS implementation that rejects non-public resolved addresses
     * at connection time, including after redirects.
     */
    static Dns publicOnlyDns() {
        return hostname -> {
            List<InetAddress> addresses = Dns.SYSTEM.lookup(hostname);
            for (InetAddress address : addresses) {
                if (!isPublicAddress(address)) {
                    throw new UnknownHostException(
                        "Blocked non-public address for " + hostname
                    );
                }
            }
            return addresses;
        };
    }

    /**
     * Application interceptor that rejects the initial request if its URL
     * points at a non-public literal address or hostname.
     */
    static Interceptor guardInterceptor() {
        return chain -> {
            HttpUrl url = chain.request().url();
            if (!isUrlAllowed(url)) {
                throw new IOException(
                    "Blocked non-public address " + url.host()
                );
            }
            return chain.proceed(chain.request());
        };
    }

    static boolean isUrlAllowed(HttpUrl url) {
        if (url == null) {
            return false;
        }
        String host = url.host();
        if (DomainNames.isIpAddress(host)) {
            try {
                return isPublicAddress(InetAddress.getByName(unbracket(host)));
            } catch (UnknownHostException e) {
                return false;
            }
        }
        return resolvesOnlyToPublicAddresses(host);
    }

    static boolean isPublicAddress(InetAddress address) {
        if (
            address.isAnyLocalAddress() ||
            address.isLoopbackAddress() ||
            address.isLinkLocalAddress() ||
            address.isSiteLocalAddress() ||
            address.isMulticastAddress()
        ) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == IPV4_LENGTH) {
            int first = bytes[0] & BYTE_MASK;
            int second = bytes[1] & BYTE_MASK;
            if (first == 0 || first >= IPV4_RESERVED_FIRST) {
                return false;
            }
            if (isTailscaleIpv4(first, second)) {
                return false;
            }
            return !(
                first == IPV4_BENCHMARK_FIRST &&
                (second == IPV4_BENCHMARK_SECOND_LOW ||
                    second == IPV4_BENCHMARK_SECOND_HIGH)
            );
        }
        if (bytes.length == IPV6_LENGTH) {
            // Only global unicast 2000::/3. This rejects Tailscale's ULA
            // range fd7a:115c:a1e0::/48, all other ULA, link-local,
            // loopback, and multicast IPv6 addresses.
            return (bytes[0] & IPV6_GLOBAL_UNICAST_MASK) ==
                IPV6_GLOBAL_UNICAST_PREFIX;
        }
        return false;
    }

    private static boolean isTailscaleIpv4(int first, int second) {
        return first == TAILSCALE_IPV4_FIRST &&
            second >= TAILSCALE_IPV4_SECOND_MIN &&
            second <= TAILSCALE_IPV4_SECOND_MAX;
    }

    private static String unbracket(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }
}
