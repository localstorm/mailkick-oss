package co.kuznetsov.mailkick.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Configuration for the sender-domain trust scorer's brand allowlist.
 *
 * <p>Brands are keyed by a normalized brand name and map to the legitimate
 * registrable domains for that brand. Configured brands are merged with the
 * built-in defaults unless {@link #isReplaceDefaults()} is {@code true}.</p>
 */
public final class SenderTrustConfig {

    private boolean replaceDefaults;

    private Map<String, Set<String>> brands = Collections.emptyMap();

    /**
     * Returns {@code true} when the configured brands should replace the
     * built-in defaults instead of being merged with them.
     *
     * @return {@code true} to replace the built-in defaults
     */
    public boolean isReplaceDefaults() {
        return replaceDefaults;
    }

    /**
     * Sets whether configured brands replace the built-in defaults.
     *
     * @param replaceDefaults {@code true} to replace the built-in defaults
     */
    public void setReplaceDefaults(boolean replaceDefaults) {
        this.replaceDefaults = replaceDefaults;
    }

    /**
     * Returns the configured brand-name to legitimate-domain mappings.
     *
     * @return unmodifiable brand map, never {@code null}
     */
    public Map<String, Set<String>> getBrands() {
        return brands;
    }

    /**
     * Sets the brand-name to legitimate-domain mappings. Names and domains are
     * trimmed and lowercased.
     *
     * @param brands brand map, or {@code null} for an empty allowlist
     */
    public void setBrands(Map<String, Set<String>> brands) {
        if (brands == null || brands.isEmpty()) {
            this.brands = Collections.emptyMap();
            return;
        }
        Map<String, Set<String>> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : brands.entrySet()) {
            String name = entry.getKey() == null
                ? ""
                : entry.getKey().trim().toLowerCase(Locale.ROOT);
            Set<String> domains = new LinkedHashSet<>();
            if (entry.getValue() != null) {
                for (String domain : entry.getValue()) {
                    if (domain != null && !domain.isBlank()) {
                        domains.add(domain.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
            normalized.put(name, Collections.unmodifiableSet(domains));
        }
        this.brands = Collections.unmodifiableMap(normalized);
    }
}
