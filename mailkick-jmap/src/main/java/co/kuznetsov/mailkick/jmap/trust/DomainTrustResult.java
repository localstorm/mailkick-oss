package co.kuznetsov.mailkick.jmap.trust;

import java.util.List;

/**
 * Result of a domain trust analysis.
 */
record DomainTrustResult(
    int score,
    boolean available,
    List<String> reasons
) {

    static DomainTrustResult unavailable() {
        return new DomainTrustResult(-1, false, List.of());
    }
}
