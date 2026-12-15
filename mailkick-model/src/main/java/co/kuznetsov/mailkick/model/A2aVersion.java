package co.kuznetsov.mailkick.model;

/**
 * The A2A wire-format version used to serialise and parse requests for a remote agent.
 *
 * <p>Only {@link #V0_3} is currently supported — the {@code kind}-discriminated message and
 * part format used by FastA2A-based servers such as Agent Zero. Newer versions (e.g. the
 * member-name-discriminated v1.0 format) can be added as additional values.
 */
public enum A2aVersion {

    /** A2A v0.3 wire format ({@code kind} discriminator, {@code message/send} + {@code tasks/get}). */
    V0_3("0.3");

    private final String wireValue;

    A2aVersion(String wireValue) {
        this.wireValue = wireValue;
    }

    /**
     * Returns the value used in the config XML {@code version} attribute.
     *
     * @return the wire value (e.g. {@code "0.3"})
     */
    public String getWireValue() {
        return wireValue;
    }

    /**
     * Resolves a version from its config wire value.
     *
     * @param value the raw config value, may be {@code null} or blank
     * @return the matching version, or {@code null} when unknown
     */
    public static A2aVersion fromWireValue(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        for (A2aVersion version : values()) {
            if (version.wireValue.equalsIgnoreCase(value.trim())) {
                return version;
            }
        }
        return null;
    }
}
