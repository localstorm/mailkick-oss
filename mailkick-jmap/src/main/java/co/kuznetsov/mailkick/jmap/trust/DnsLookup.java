package co.kuznetsov.mailkick.jmap.trust;

import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.naming.Context;
import javax.naming.NameNotFoundException;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * DNS lookups for the domain trust scorer, using the JDK's built-in DNS provider.
 */
final class DnsLookup {

    private static final Logger LOG = LoggerFactory.getLogger(DnsLookup.class);

    private static final String DNS_CONTEXT_FACTORY =
        "com.sun.jndi.dns.DnsContextFactory";
    private static final String DNS_PROVIDER_URL = "dns:";
    private static final String SPF_PREFIX = "v=spf1";
    private static final String DMARC_PREFIX = "_dmarc.";
    private static final String REVERSE_SUFFIX = ".in-addr.arpa";
    private static final Pattern DMARC_POLICY = Pattern.compile(
        "\\bp\\s*=\\s*([a-z]+)",
        Pattern.CASE_INSENSITIVE
    );
    private static final int IPV4_PARTS = 4;

    private DnsLookup() {
    }

    static DnsInfo lookup(String host) {
        QueryResult a = query(host, "A");
        QueryResult aaaa = query(host, "AAAA");
        QueryResult mx = query(host, "MX");
        QueryResult txt = query(host, "TXT");
        QueryResult dmarc = query(DMARC_PREFIX + host, "TXT");

        List<String> txtRecords = txt.values()
            .stream()
            .map(DnsLookup::cleanTxt)
            .toList();
        boolean spf = txtRecords
            .stream()
            .anyMatch(value -> value.toLowerCase(Locale.ROOT).startsWith(SPF_PREFIX));

        String dmarcRecord = String.join(
            " ",
            dmarc.values().stream().map(DnsLookup::cleanTxt).toList()
        ).trim();
        String dmarcPolicy = null;
        Matcher matcher = DMARC_POLICY.matcher(dmarcRecord);
        if (matcher.find()) {
            dmarcPolicy = matcher.group(1).toLowerCase(Locale.ROOT);
        }

        List<String> mxHosts = new ArrayList<>();
        for (String value : mx.values()) {
            String[] parts = value.trim().split("\\s+");
            if (parts.length > 0) {
                mxHosts.add(stripTrailingDot(parts[parts.length - 1]).toLowerCase(Locale.ROOT));
            }
        }

        boolean available = a.ok() || aaaa.ok() || mx.ok() || txt.ok() || dmarc.ok();
        return new DnsInfo(
            available,
            a.values(),
            aaaa.values(),
            mxHosts,
            spf,
            !dmarcRecord.isEmpty(),
            dmarcPolicy
        );
    }

    /**
     * Returns the first MX host without forward-confirmed reverse DNS, or {@code null}.
     */
    static MxPtrResult findBadMxPtr(List<String> mxHosts) {
        for (String mx : mxHosts) {
            QueryResult addresses = query(mx, "A");
            if (!addresses.ok() || addresses.values().isEmpty()) {
                continue;
            }
            for (String ip : addresses.values()) {
                String ptr = reverseLookup(ip);
                boolean forwardConfirmed = false;
                if (ptr != null) {
                    QueryResult forward = query(ptr, "A");
                    forwardConfirmed = forward.values().contains(ip);
                }
                if (ptr == null || !forwardConfirmed) {
                    return new MxPtrResult(mx, ip, ptr, forwardConfirmed);
                }
            }
        }
        return null;
    }

    private static String reverseLookup(String ip) {
        String[] parts = ip.split("\\.");
        if (parts.length != IPV4_PARTS) {
            return null;
        }
        String reverse = parts[IPV4_PARTS - 1] + "." + parts[2] + "." + parts[1] + "." + parts[0] +
            REVERSE_SUFFIX;
        QueryResult result = query(reverse, "PTR");
        if (!result.ok() || result.values().isEmpty()) {
            return null;
        }
        return stripTrailingDot(result.values().get(0)).toLowerCase(Locale.ROOT);
    }

    private static QueryResult query(String name, String type) {
        Hashtable<String, String> environment = new Hashtable<>();
        environment.put(Context.INITIAL_CONTEXT_FACTORY, DNS_CONTEXT_FACTORY);
        environment.put(Context.PROVIDER_URL, DNS_PROVIDER_URL);
        DirContext context = null;
        try {
            context = new InitialDirContext(environment);
            Attributes attributes = context.getAttributes(name, new String[]{type});
            Attribute attribute = attributes.get(type);
            List<String> values = new ArrayList<>();
            if (attribute != null) {
                NamingEnumeration<?> enumeration = attribute.getAll();
                try {
                    while (enumeration.hasMore()) {
                        values.add(String.valueOf(enumeration.next()));
                    }
                } finally {
                    enumeration.close();
                }
            }
            return new QueryResult(true, values);
        } catch (NameNotFoundException e) {
            return new QueryResult(true, List.of());
        } catch (NamingException e) {
            LOG.debug("DNS lookup failed for {} {}: {}", name, type, e.getMessage());
            return new QueryResult(false, List.of());
        } finally {
            close(context);
        }
    }

    private static void close(DirContext context) {
        if (context == null) {
            return;
        }
        try {
            context.close();
        } catch (NamingException e) {
            LOG.debug("Failed to close DNS context: {}", e.getMessage());
        }
    }

    private static String cleanTxt(String raw) {
        String value = raw.trim();
        while (value.startsWith("\"")) {
            value = value.substring(1);
        }
        while (value.endsWith("\"")) {
            value = value.substring(0, value.length() - 1);
        }
        return value.replace("\" \"", "");
    }

    private static String stripTrailingDot(String value) {
        return value.endsWith(".") ? value.substring(0, value.length() - 1) : value;
    }

    private record QueryResult(boolean ok, List<String> values) {
    }

    record DnsInfo(
        boolean available,
        List<String> ipv4,
        List<String> ipv6,
        List<String> mx,
        boolean spf,
        boolean dmarc,
        String dmarcPolicy
    ) {
        boolean resolves() {
            return !ipv4.isEmpty() || !ipv6.isEmpty();
        }
    }

    record MxPtrResult(String mx, String ip, String ptr, boolean forwardConfirmed) {
    }
}
