package co.kuznetsov.mailkick.jmap.trust;

import co.kuznetsov.mailkick.model.SenderTrustConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Heuristic sender-domain trust score, ported from the {@code domain-trust} method.
 *
 * <p>The result is a non-negative integer triage heuristic: higher scores indicate
 * greater risk. The score is not a calibrated probability and no verdict is
 * derived from it. A failed lookup is retried up to {@value #MAX_RETRIES} times
 * with a {@value #RETRY_DELAY_SECONDS}-second pause, then reported as
 * {@link #UNKNOWN_SCORE}.</p>
 */
public final class DomainTrustScorer {

    private static final Logger LOG = LoggerFactory.getLogger(
        DomainTrustScorer.class
    );

    /**
     * Score returned when the trust check could not be completed.
     */
    public static final int UNKNOWN_SCORE = -1;

    private static final DomainTrustScorer INSTANCE = new DomainTrustScorer();

    private static final int MAX_RETRIES = 5;
    private static final int RETRY_DELAY_SECONDS = 10;
    private static final long RETRY_DELAY_MILLIS = TimeUnit.SECONDS.toMillis(
        RETRY_DELAY_SECONDS
    );
    private static final int SOURCE_TIMEOUT_SECONDS = 13;

    private static final long SUCCESS_CACHE_TTL_MILLIS = TimeUnit.HOURS.toMillis(24);
    private static final long FAILURE_CACHE_TTL_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private static final int MAX_CACHE_ENTRIES = 10_000;

    private static final long MILLIS_PER_DAY = 86_400_000L;

    private static final int POINTS_BLOCKLIST = 100;
    private static final int POINTS_BRAND_IMPERSONATION = 60;
    private static final int POINTS_BRAND_LOOKALIKE = 25;
    private static final int POINTS_GSB_UNSAFE = 60;
    private static final int POINTS_GSB_SOME_UNSAFE = 40;
    private static final int POINTS_GSB_UNCOMMON_DOWNLOADS = 15;
    private static final int POINTS_AGE_LT_ONE_DAY = 45;
    private static final int POINTS_AGE_LT_SEVEN_DAYS = 35;
    private static final int POINTS_AGE_LT_THIRTY_DAYS = 20;
    private static final int POINTS_AGE_LT_NINETY_DAYS = 8;
    private static final int POINTS_AGE_UNAVAILABLE = 5;
    private static final int POINTS_OTX_BASE = 5;
    private static final int POINTS_OTX_PER_PULSE = 5;
    private static final int POINTS_OTX_MAX = 25;
    private static final int POINTS_NO_RESOLVE = 15;
    private static final int POINTS_NO_MX_YOUNG = 5;
    private static final int POINTS_NO_SPF_YOUNG = 5;
    private static final int POINTS_BAD_PTR_YOUNG = 15;
    private static final int POINTS_RANDOM_LABEL = 20;
    private static final int POINTS_DMARC_WEAK_YOUNG = 10;
    private static final int POINTS_TLS_FAIL_YOUNG = 10;
    private static final int POINTS_CERT_LT_SEVEN_DAYS = 10;
    private static final int POINTS_CERT_LT_THIRTY_DAYS = 5;
    private static final int POINTS_CLOAKING = 15;
    private static final int POINTS_CLOUDFLARE_YOUNG = 5;
    private static final int POINTS_MAIL_ONLY = 10;
    private static final int POINTS_REDIRECT = 10;
    private static final int POINTS_SUSPICIOUS_TLD_YOUNG = 5;
    private static final int POINTS_PUNYCODE = 30;
    private static final int POINTS_RAW_IP = 50;

    private static final int GSB_UNSAFE = 2;
    private static final int GSB_SOME_UNSAFE = 3;
    private static final int GSB_UNCOMMON_DOWNLOADS = 5;

    private static final double AGE_ONE_DAY = 1.0;
    private static final double AGE_SEVEN_DAYS = 7.0;
    private static final double AGE_THIRTY_DAYS = 30.0;
    private static final double AGE_NINETY_DAYS = 90.0;
    private static final double AGE_THREE_HUNDRED_SIXTY_FIVE_DAYS = 365.0;

    private static final int HTTP_STATUS_OK = 200;

    private static final String DMARC_POLICY_NONE = "none";
    private static final String PUNYCODE_PREFIX = "xn--";

    private static final Set<String> SUSPICIOUS_TLDS = Set.of(
        "live", "xyz", "top", "click", "link", "shop", "site", "online", "club",
        "icu", "buzz", "rest", "monster", "quest", "cyou", "sbs", "cfd", "lol",
        "autos", "bond", "beauty", "hair", "skin", "makeup", "mom", "boats",
        "yachts", "homes", "motorcycles", "casa", "wiki", "work", "support",
        "help", "today", "world", "life", "fun", "store", "space", "website",
        "host", "press", "pw", "cc", "tk", "ml", "ga", "cf", "gq"
    );

    private final ConcurrentHashMap<String, CacheEntry> cache =
        new ConcurrentHashMap<>();
    private final Blocklist blocklist = Blocklist.load();

    private DomainTrustScorer() {
    }

    /**
     * Returns the trust score for the domain of the supplied email address.
     *
     * @param address sender email address or bare domain
     * @return the score, or {@link #UNKNOWN_SCORE} when no score could be obtained
     */
    public static int scoreAddress(String address) {
        return scoreAddress(address, null);
    }

    /**
     * Returns the trust score for the domain of the supplied email address,
     * using the configured brand allowlist.
     *
     * @param address      sender email address or bare domain
     * @param senderTrust  configured brand allowlist, or {@code null} for defaults
     * @return the score, or {@link #UNKNOWN_SCORE} when no score could be obtained
     */
    public static int scoreAddress(
        String address,
        SenderTrustConfig senderTrust
    ) {
        return INSTANCE.score(
            address,
            DomainNames.extractHost(address),
            senderTrust
        );
    }

    private int score(
        String address,
        String host,
        SenderTrustConfig senderTrust
    ) {
        if (host == null) {
            return UNKNOWN_SCORE;
        }
        Map<String, Set<String>> brands = BrandMatcher.effectiveBrands(
            senderTrust
        );
        long now = System.currentTimeMillis();
        CacheEntry cached = cache.get(host);
        if (
            cached != null &&
            cached.expiresAt() > now &&
            cached.brands().equals(brands)
        ) {
            LOG.debug(
                "senderTrustScore sender={} domain={} score={} (cached)",
                address,
                host,
                cached.score()
            );
            return cached.score();
        }

        boolean blocklisted = blocklist.contains(host);
        DomainTrustResult result = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                result = analyze(host, blocklisted, brands);
            } catch (RuntimeException e) {
                LOG.warn(
                    "senderTrustScore analysis for sender={} domain={} failed: {}",
                    address,
                    host,
                    e.getMessage()
                );
                result = null;
            }
            if (result != null && result.available()) {
                cache.put(
                    host,
                    new CacheEntry(
                        result.score(),
                        System.currentTimeMillis() + SUCCESS_CACHE_TTL_MILLIS,
                        brands
                    )
                );
                trimCache();
                LOG.info(
                    "senderTrustScore sender={} domain={} score={} reasons={}",
                    address,
                    host,
                    result.score(),
                    result.reasons()
                );
                return result.score();
            }
            if (attempt < MAX_RETRIES) {
                LOG.warn(
                    "senderTrustScore lookup for sender={} domain={} failed (attempt {}/{}); retrying in {} seconds",
                    address,
                    host,
                    attempt + 1,
                    MAX_RETRIES + 1,
                    RETRY_DELAY_SECONDS
                );
                if (!sleepBeforeRetry()) {
                    return UNKNOWN_SCORE;
                }
            }
        }

        LOG.warn(
            "senderTrustScore sender={} domain={} score=unknown after {} attempts",
            address,
            host,
            MAX_RETRIES + 1
        );
        cache.put(
            host,
            new CacheEntry(
                UNKNOWN_SCORE,
                System.currentTimeMillis() + FAILURE_CACHE_TTL_MILLIS,
                brands
            )
        );
        trimCache();
        return UNKNOWN_SCORE;
    }

    private DomainTrustResult analyze(
        String host,
        boolean blocklisted,
        Map<String, Set<String>> brands
    ) {
        if (DomainNames.isIpAddress(host)) {
            return new DomainTrustResult(
                POINTS_RAW_IP,
                true,
                List.of("host is a raw IP address")
            );
        }
        if (!NetworkPolicy.resolvesOnlyToPublicAddresses(host)) {
            return new DomainTrustResult(
                POINTS_RAW_IP,
                true,
                List.of("host resolves to a non-public address")
            );
        }

        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        RdapLookup.RdapResult rdap = new RdapLookup.RdapResult(false, null);
        DnsLookup.DnsInfo dns = new DnsLookup.DnsInfo(
            false,
            List.of(),
            List.of(),
            List.of(),
            false,
            false,
            null
        );
        TlsProbe.TlsResult tls = new TlsProbe.TlsResult(false, null);
        CertificateTransparencyLookup.CtResult certificates =
            new CertificateTransparencyLookup.CtResult(false, null);
        OtxLookup.OtxResult otx = new OtxLookup.OtxResult(false, 0, false);
        SafeBrowsingLookup.GsbResult gsb =
            new SafeBrowsingLookup.GsbResult(false, -1);
        HttpProbe.HttpProbeResult desktop = HttpProbe.HttpProbeResult.empty();
        try {
            Future<RdapLookup.RdapResult> rdapFuture = pool.submit(
                () -> RdapLookup.lookup(host)
            );
            Future<DnsLookup.DnsInfo> dnsFuture = pool.submit(
                () -> DnsLookup.lookup(host)
            );
            Future<TlsProbe.TlsResult> tlsFuture = pool.submit(
                () -> TlsProbe.probe(host)
            );
            Future<CertificateTransparencyLookup.CtResult> certFuture =
                pool.submit(() -> CertificateTransparencyLookup.lookup(host));
            Future<OtxLookup.OtxResult> otxFuture = pool.submit(
                () -> OtxLookup.lookup(host)
            );
            Future<SafeBrowsingLookup.GsbResult> gsbFuture = pool.submit(
                () -> SafeBrowsingLookup.lookup(host)
            );
            Future<HttpProbe.HttpProbeResult> httpFuture = pool.submit(
                () -> HttpProbe.probe(host, HttpProbe.USER_AGENT_DESKTOP)
            );

            rdap = await(rdapFuture, rdap);
            dns = await(dnsFuture, dns);
            tls = await(tlsFuture, tls);
            certificates = await(certFuture, certificates);
            otx = await(otxFuture, otx);
            gsb = await(gsbFuture, gsb);
            desktop = await(httpFuture, desktop);
        } finally {
            pool.shutdownNow();
        }

        HttpProbe.HttpProbeResult mobile = HttpProbe.HttpProbeResult.empty();
        if (desktop.blocked()) {
            ExecutorService mobilePool = Executors.newVirtualThreadPerTaskExecutor();
            try {
                mobile = await(
                    mobilePool.submit(
                        () -> HttpProbe.probe(host, HttpProbe.USER_AGENT_MOBILE)
                    ),
                    mobile
                );
            } finally {
                mobilePool.shutdownNow();
            }
        }

        boolean sourceSucceeded = rdap.ok() ||
            dns.available() ||
            tls.ok() ||
            certificates.ok() ||
            otx.ok() ||
            gsb.ok() ||
            desktop.ok();
        if (!sourceSucceeded) {
            return DomainTrustResult.unavailable();
        }

        Instant now = Instant.now();
        Score score = new Score();
        if (blocklisted) {
            score.add(POINTS_BLOCKLIST, "listed in local blocklist");
        }

        Instant firstSeen = earliest(
            rdap.registration(),
            certificates.earliest(),
            tls.notBefore()
        );
        Double ageDays = null;
        if (firstSeen != null) {
            ageDays = Duration.between(firstSeen, now).toMillis() /
                (double) MILLIS_PER_DAY;
            if (ageDays < AGE_ONE_DAY) {
                score.add(POINTS_AGE_LT_ONE_DAY, "registered less than 24 hours ago");
            } else if (ageDays < AGE_SEVEN_DAYS) {
                score.add(
                    POINTS_AGE_LT_SEVEN_DAYS,
                    "registered less than 7 days ago"
                );
            } else if (ageDays < AGE_THIRTY_DAYS) {
                score.add(
                    POINTS_AGE_LT_THIRTY_DAYS,
                    "registered less than 30 days ago"
                );
            } else if (ageDays < AGE_NINETY_DAYS) {
                score.add(
                    POINTS_AGE_LT_NINETY_DAYS,
                    "registered less than 90 days ago"
                );
            }
        } else {
            score.add(POINTS_AGE_UNAVAILABLE, "registration age unavailable");
        }
        boolean youngMail =
            ageDays == null || ageDays < AGE_THREE_HUNDRED_SIXTY_FIVE_DAYS;
        boolean protectedDomain = BrandMatcher.isProtected(host, brands);

        for (
            BrandMatcher.BrandMatch match : BrandMatcher.matches(host, brands)
        ) {
            String detail = match.brand() + " (" + match.reason() + ")";
            if (
                "fuzzy".equals(match.kind()) &&
                ageDays != null &&
                ageDays >= AGE_THREE_HUNDRED_SIXTY_FIVE_DAYS
            ) {
                score.add(
                    POINTS_BRAND_LOOKALIKE,
                    "possible brand look-alike: " + detail
                );
            } else {
                score.add(
                    POINTS_BRAND_IMPERSONATION,
                    "brand impersonation: " + detail
                );
            }
        }

        if (gsb.ok()) {
            if (gsb.code() == GSB_UNSAFE) {
                score.add(
                    POINTS_GSB_UNSAFE,
                    "Google Safe Browsing: this site is unsafe"
                );
            } else if (gsb.code() == GSB_SOME_UNSAFE) {
                score.add(
                    POINTS_GSB_SOME_UNSAFE,
                    "Google Safe Browsing: some pages on this site are unsafe"
                );
            } else if (gsb.code() == GSB_UNCOMMON_DOWNLOADS) {
                score.add(
                    POINTS_GSB_UNCOMMON_DOWNLOADS,
                    "Google Safe Browsing: hosts uncommon downloads"
                );
            }
        }

        if (
            otx.ok() &&
            otx.pulses() > 0 &&
            !otx.whitelisted() &&
            !protectedDomain
        ) {
            int points = Math.min(
                POINTS_OTX_MAX,
                POINTS_OTX_BASE + POINTS_OTX_PER_PULSE * otx.pulses()
            );
            score.add(points, "AlienVault OTX: " + otx.pulses() + " pulse(s)");
        }

        if (!dns.resolves()) {
            score.add(POINTS_NO_RESOLVE, "domain does not resolve");
        }
        if (ageDays != null && ageDays < AGE_THIRTY_DAYS) {
            if (dns.mx().isEmpty()) {
                score.add(POINTS_NO_MX_YOUNG, "no MX record on a young domain");
            }
            if (!dns.spf()) {
                score.add(POINTS_NO_SPF_YOUNG, "no SPF record on a young domain");
            }
        }

        if (youngMail && !dns.mx().isEmpty()) {
            DnsLookup.MxPtrResult badPtr = DnsLookup.findBadMxPtr(dns.mx());
            if (badPtr != null) {
                score.add(
                    POINTS_BAD_PTR_YOUNG,
                    "MX host has no forward-confirmed PTR (" + badPtr.mx() + ")"
                );
            }
        }

        String randomReason = DomainNames.randomLabelReason(host);
        if (randomReason != null) {
            score.add(
                POINTS_RANDOM_LABEL,
                "random-looking domain label (" + randomReason + ")"
            );
        }

        if (!dns.mx().isEmpty() && youngMail) {
            if (DMARC_POLICY_NONE.equals(dns.dmarcPolicy())) {
                score.add(
                    POINTS_DMARC_WEAK_YOUNG,
                    "DMARC p=none on a mail-sending domain"
                );
            } else if (!dns.dmarc()) {
                score.add(
                    POINTS_DMARC_WEAK_YOUNG,
                    "no DMARC record on a mail-sending domain"
                );
            }
        }

        if (
            !tls.ok() &&
            dns.resolves() &&
            (ageDays == null || ageDays < AGE_NINETY_DAYS)
        ) {
            score.add(POINTS_TLS_FAIL_YOUNG, "TLS handshake failed");
        }
        if (
            tls.notBefore() != null &&
            (ageDays == null || ageDays < AGE_NINETY_DAYS)
        ) {
            long certificateAgeDays = Duration.between(tls.notBefore(), now).toDays();
            if (certificateAgeDays < AGE_SEVEN_DAYS) {
                score.add(
                    POINTS_CERT_LT_SEVEN_DAYS,
                    "TLS certificate issued less than 7 days ago"
                );
            } else if (certificateAgeDays < AGE_THIRTY_DAYS) {
                score.add(
                    POINTS_CERT_LT_THIRTY_DAYS,
                    "TLS certificate issued less than 30 days ago"
                );
            }
        }

        if (
            desktop.blocked() &&
            mobile.status() != null &&
            mobile.status() == HTTP_STATUS_OK &&
            !mobile.blocked()
        ) {
            score.add(
                POINTS_CLOAKING,
                "cloaking: blocked for desktop UA, served to mobile UA"
            );
        } else if (
            desktop.blocked() &&
            ageDays != null &&
            ageDays < AGE_THIRTY_DAYS
        ) {
            score.add(
                POINTS_CLOUDFLARE_YOUNG,
                "Cloudflare challenge/block page on a young domain"
            );
        }

        if (
            !dns.ipv4().isEmpty() &&
            !dns.mx().isEmpty() &&
            desktop.status() == null &&
            !tls.ok()
        ) {
            score.add(
                POINTS_MAIL_ONLY,
                "mail-only domain with no reachable web endpoint"
            );
        }

        String finalHost = DomainNames.extractHost(desktop.finalUrl());
        if (
            finalHost != null &&
            !DomainNames.registrableDomain(finalHost).equals(
                DomainNames.registrableDomain(host)
            ) &&
            !BrandMatcher.isProtected(finalHost, brands)
        ) {
            score.add(
                POINTS_REDIRECT,
                "redirects to an unrelated domain (" + finalHost + ")"
            );
        }

        int dot = host.lastIndexOf('.');
        String tld = dot >= 0
            ? host.substring(dot + 1).toLowerCase(Locale.ROOT)
            : host.toLowerCase(Locale.ROOT);
        if (
            SUSPICIOUS_TLDS.contains(tld) &&
            ageDays != null &&
            ageDays < AGE_NINETY_DAYS
        ) {
            score.add(
                POINTS_SUSPICIOUS_TLD_YOUNG,
                "." + tld + " TLD on a domain younger than 90 days"
            );
        }

        for (String label : host.split("\\.")) {
            if (label.startsWith(PUNYCODE_PREFIX)) {
                score.add(POINTS_PUNYCODE, "punycode/IDN hostname");
                break;
            }
        }

        return new DomainTrustResult(
            score.value(),
            true,
            List.copyOf(score.reasons())
        );
    }

    private static <T> T await(Future<T> future, T fallback) {
        try {
            return future.get(SOURCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fallback;
        } catch (ExecutionException | TimeoutException e) {
            LOG.debug("Domain trust source failed: {}", e.getMessage());
            return fallback;
        }
    }

    private static boolean sleepBeforeRetry() {
        try {
            Thread.sleep(RETRY_DELAY_MILLIS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Instant earliest(Instant... values) {
        Instant earliest = null;
        for (Instant value : values) {
            if (value != null && (earliest == null || value.isBefore(earliest))) {
                earliest = value;
            }
        }
        return earliest;
    }

    private void trimCache() {
        if (cache.size() > MAX_CACHE_ENTRIES) {
            cache.clear();
        }
    }

    private record CacheEntry(
        int score,
        long expiresAt,
        Map<String, Set<String>> brands
    ) {
    }

    private static final class Score {

        private int value;
        private final List<String> reasons = new ArrayList<>();

        void add(int points, String reason) {
            value += points;
            reasons.add(points + " " + reason);
        }

        int value() {
            return value;
        }

        List<String> reasons() {
            return reasons;
        }
    }
}
