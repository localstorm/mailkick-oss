package co.kuznetsov.mailkick.jmap.trust;

import java.net.IDN;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Set;

/**
 * Host and date helpers shared by the domain trust scorer.
 */
final class DomainNames {

    private static final Set<String> MULTI_SUFFIXES = Set.of(
        "co.uk", "com.au", "co.jp", "co.nz", "com.br", "co.za", "com.mx",
        "com.sg", "com.tr", "com.cn", "com.hk", "co.in", "co.kr", "co.il",
        "com.ar", "com.pl", "com.ua", "net.au", "org.uk", "gov.uk", "ac.uk",
        "edu.au", "gov.au", "com.my", "com.ph", "com.tw", "com.vn", "co.id",
        "com.sa", "com.eg", "com.ng", "co.ke"
    );

    private static final int IPV4_PARTS = 4;
    private static final int MULTI_SUFFIX_LABEL_COUNT = 3;
    private static final int MAX_OCTET_DIGITS = 3;
    private static final int MAX_OCTET_VALUE = 255;

    private static final int MIN_RANDOM_LABEL_LETTERS = 5;
    private static final int MIN_CONSONANT_RUN = 5;
    private static final int MIN_RANDOM_LABEL_LENGTH = 7;
    private static final String VOWELS = "aeiouy";

    private DomainNames() {
    }

    static String extractHost(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.contains("://")) {
            try {
                value = URI.create(value).getHost();
            } catch (IllegalArgumentException e) {
                return null;
            }
            if (value == null) {
                return null;
            }
        }
        int at = value.lastIndexOf('@');
        if (at >= 0) {
            value = value.substring(at + 1);
        }
        value = strip(value, '<', '>');
        value = strip(value, '[', ']');
        if (value.endsWith(".")) {
            value = value.substring(0, value.length() - 1);
        }
        value = value.toLowerCase(Locale.ROOT);
        if (
            value.isEmpty() ||
            value.contains("/") ||
            value.contains(" ") ||
            value.contains("@")
        ) {
            return null;
        }
        if (isIpAddress(value)) {
            return value;
        }
        try {
            return IDN.toASCII(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String strip(String value, char open, char close) {
        String result = value;
        while (result.startsWith(String.valueOf(open))) {
            result = result.substring(1);
        }
        while (result.endsWith(String.valueOf(close))) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    static String registrableDomain(String host) {
        String normalized = host.endsWith(".")
            ? host.substring(0, host.length() - 1)
            : host;
        normalized = normalized.toLowerCase(Locale.ROOT);
        String[] labels = normalized.split("\\.");
        if (labels.length <= 2) {
            return normalized;
        }
        String lastTwo = labels[labels.length - 2] + "." + labels[labels.length - 1];
        if (MULTI_SUFFIXES.contains(lastTwo)) {
            return labels[labels.length - MULTI_SUFFIX_LABEL_COUNT] + "." + lastTwo;
        }
        return lastTwo;
    }

    static boolean isIpAddress(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length != IPV4_PARTS) {
            return false;
        }
        for (String part : parts) {
            if (
                part.isEmpty() ||
                part.length() > MAX_OCTET_DIGITS
            ) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) {
                    return false;
                }
            }
            if (Integer.parseInt(part) > MAX_OCTET_VALUE) {
                return false;
            }
        }
        return true;
    }

    static String randomLabelReason(String host) {
        String registrable = registrableDomain(host);
        int lastDot = registrable.lastIndexOf('.');
        String label = lastDot >= 0
            ? registrable.substring(0, lastDot)
            : registrable;
        int letters = 0;
        int vowels = 0;
        for (int i = 0; i < label.length(); i++) {
            char c = label.charAt(i);
            if (Character.isLetter(c)) {
                letters++;
                if (VOWELS.indexOf(c) >= 0) {
                    vowels++;
                }
            }
        }
        if (letters < MIN_RANDOM_LABEL_LETTERS) {
            return null;
        }
        if (vowels == 0) {
            return "no vowels in a " + letters + "-letter label";
        }
        int longestRun = 0;
        int currentRun = 0;
        for (int i = 0; i < label.length(); i++) {
            if (VOWELS.indexOf(label.charAt(i)) >= 0) {
                currentRun = 0;
            } else {
                currentRun++;
                longestRun = Math.max(longestRun, currentRun);
            }
        }
        if (
            longestRun >= MIN_CONSONANT_RUN &&
            label.length() >= MIN_RANDOM_LABEL_LENGTH
        ) {
            return "long consonant run in label";
        }
        return null;
    }

    static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            // Fall through to less strict formats.
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException e) {
            // Fall through to a date-only value.
        }
        try {
            return LocalDate.parse(value).atStartOfDay().toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
