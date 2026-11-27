package co.kuznetsov.mailkick.jmap.trust;

import co.kuznetsov.mailkick.model.SenderTrustConfig;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Protected brand list and impersonation matching.
 */
final class BrandMatcher {

    private static final Map<String, Set<String>> DEFAULT_BRANDS = buildBrands();

    private static final Set<String> PHISH_WORDS = Set.of(
        "secure", "security", "login", "signin", "verify", "verification",
        "support", "account", "update", "service", "help", "online", "portal",
        "auth", "billing", "payment", "payments", "wallet", "invoice", "alert",
        "notify", "notification", "customer", "client", "web", "app", "mail",
        "office", "cloud", "docs", "drive", "id", "sso", "mfa", "2fa", "reset",
        "password", "confirm", "confirmation", "team", "corporate", "access",
        "connect"
    );

    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]");

    private static final int MIN_BRAND_LENGTH = 4;
    private static final int FUZZY_MAX_DISTANCE = 2;
    private static final int MIN_FUZZY_LENGTH = 6;
    private static final int FUZZY_LENGTH_DELTA = 2;

    private BrandMatcher() {
    }

    static Map<String, Set<String>> effectiveBrands(
        SenderTrustConfig senderTrust
    ) {
        if (senderTrust == null) {
            return DEFAULT_BRANDS;
        }
        Map<String, Set<String>> brands = new LinkedHashMap<>();
        if (!senderTrust.isReplaceDefaults()) {
            brands.putAll(DEFAULT_BRANDS);
        }
        brands.putAll(senderTrust.getBrands());
        return Collections.unmodifiableMap(brands);
    }

    static List<BrandMatch> matches(
        String host,
        Map<String, Set<String>> brands
    ) {
        String registrable = DomainNames.registrableDomain(host);
        Set<String> legitimateDomains = legitimateDomains(brands);
        if (legitimateDomains.contains(registrable)) {
            return List.of();
        }
        String label = registrable;
        int lastDot = registrable.lastIndexOf('.');
        if (lastDot >= 0) {
            label = registrable.substring(0, lastDot);
        }
        String normalized = normalizeLabel(label);
        String[] labels = host.split("\\.");
        List<BrandMatch> matches = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : brands.entrySet()) {
            String brand = entry.getKey();
            Set<String> legitimate = entry.getValue();
            if (legitimate.contains(registrable)) {
                continue;
            }
            String normalizedBrand = normalizeLabel(brand);
            if (normalizedBrand.isEmpty()) {
                continue;
            }
            if (hasBrandSubdomain(labels, normalizedBrand)) {
                matches.add(
                    new BrandMatch(
                        brand,
                        "exact",
                        "brand used as a subdomain of an unrelated domain"
                    )
                );
                continue;
            }
            if (normalized.equals(normalizedBrand)) {
                matches.add(
                    new BrandMatch(
                        brand,
                        "exact",
                        "exact brand label on a non-brand domain"
                    )
                );
                continue;
            }
            if (normalizedBrand.length() < MIN_BRAND_LENGTH) {
                String raw = label.toLowerCase(Locale.ROOT);
                if (
                    raw.startsWith(normalizedBrand + "-") ||
                    raw.endsWith("-" + normalizedBrand)
                ) {
                    matches.add(
                        new BrandMatch(
                            brand,
                            "separator",
                            "brand label with a separator"
                        )
                    );
                }
                continue;
            }
            if (
                normalized.contains(normalizedBrand) &&
                normalized.length() > normalizedBrand.length()
            ) {
                String rest = normalized.replaceFirst(
                    Pattern.quote(normalizedBrand),
                    ""
                );
                String raw = label.toLowerCase(Locale.ROOT);
                if (
                    raw.contains("-") ||
                    PHISH_WORDS.contains(rest) ||
                    rest.length() >= MIN_BRAND_LENGTH
                ) {
                    matches.add(
                        new BrandMatch(
                            brand,
                            "embedded",
                            "brand name embedded in the domain"
                        )
                    );
                    continue;
                }
            }
            if (
                Math.abs(normalized.length() - normalizedBrand.length()) <=
                FUZZY_LENGTH_DELTA
            ) {
                int distance = levenshtein(normalized, normalizedBrand);
                if (
                    distance > 0 &&
                    distance <= FUZZY_MAX_DISTANCE &&
                    normalized.length() >= Math.max(
                        MIN_FUZZY_LENGTH,
                        normalizedBrand.length() - FUZZY_LENGTH_DELTA
                    )
                ) {
                    matches.add(
                        new BrandMatch(
                            brand,
                            "fuzzy",
                            "edit distance " + distance + " from brand"
                        )
                    );
                }
            }
        }
        return matches;
    }

    static boolean isProtected(String host, Map<String, Set<String>> brands) {
        String registrable = DomainNames.registrableDomain(host);
        for (Set<String> domains : brands.values()) {
            if (domains.contains(registrable)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> legitimateDomains(
        Map<String, Set<String>> brands
    ) {
        Set<String> domains = new HashSet<>();
        for (Set<String> brandDomains : brands.values()) {
            domains.addAll(brandDomains);
        }
        return domains;
    }

    private static boolean hasBrandSubdomain(String[] labels, String normalizedBrand) {
        if (labels.length <= 2) {
            return false;
        }
        for (int i = 0; i < labels.length - 2; i++) {
            if (normalizeLabel(labels[i]).equals(normalizedBrand)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeLabel(String value) {
        String lowered = value.toLowerCase(Locale.ROOT);
        StringBuilder mapped = new StringBuilder(lowered.length());
        for (int i = 0; i < lowered.length(); i++) {
            char c = lowered.charAt(i);
            mapped.append(switch (c) {
                case '0' -> 'o';
                case '1' -> 'l';
                case '3' -> 'e';
                case '4' -> 'a';
                case '5' -> 's';
                case '7' -> 't';
                case '8' -> 'b';
                case '9' -> 'g';
                default -> c;
            });
        }
        String replaced = mapped.toString().replace("rn", "m").replace("vv", "w");
        return NON_ALNUM.matcher(replaced).replaceAll("");
    }

    private static int levenshtein(String first, String second) {
        if (first.equals(second)) {
            return 0;
        }
        if (first.isEmpty()) {
            return second.length();
        }
        if (second.isEmpty()) {
            return first.length();
        }
        int[] previous = new int[second.length() + 1];
        for (int j = 0; j <= second.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= first.length(); i++) {
            int[] current = new int[second.length() + 1];
            current[0] = i;
            for (int j = 1; j <= second.length(); j++) {
                int substitution = previous[j - 1] +
                    (first.charAt(i - 1) == second.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(
                    Math.min(previous[j] + 1, current[j - 1] + 1),
                    substitution
                );
            }
            previous = current;
        }
        return previous[second.length()];
    }

    private static Map<String, Set<String>> buildBrands() {
        Map<String, Set<String>> brands = new LinkedHashMap<>();
        brands.put(
            "interactivebrokers",
            Set.of(
                "interactivebrokers.com",
                "ibkr.com",
                "interactivebrokers.ca",
                "interactivebrokers.co.uk"
            )
        );
        brands.put("td", Set.of("td.com", "tdcanadatrust.com"));
        brands.put("meridian", Set.of("meridiancu.ca"));
        brands.put("kraken", Set.of("kraken.com"));
        brands.put("whitebird", Set.of("whitebird.io"));
        brands.put("enova", Set.of("enovapower.com"));
        brands.put("enbridge", Set.of("enbridgegas.com"));
        brands.put("canadalife", Set.of("canadalife.com"));
        brands.put("amazon", Set.of("amazon.com", "amazon.ca"));
        brands.put("apple", Set.of("apple.com"));
        brands.put("microsoft", Set.of("microsoft.com", "live.com", "office.com"));
        brands.put("google", Set.of("google.com"));
        brands.put("linkedin", Set.of("linkedin.com"));
        brands.put("substack", Set.of("substack.com"));
        brands.put("fastmail", Set.of("fastmail.com"));
        brands.put("proton", Set.of("proton.me", "protonmail.com"));
        brands.put("paypal", Set.of("paypal.com"));
        brands.put("netflix", Set.of("netflix.com"));
        brands.put("sjkschool", Set.of("sjkschool.org"));
        brands.put("kuznetsov", Set.of("kuznetsov.co"));
        return Collections.unmodifiableMap(brands);
    }

    record BrandMatch(String brand, String kind, String reason) {
    }
}
