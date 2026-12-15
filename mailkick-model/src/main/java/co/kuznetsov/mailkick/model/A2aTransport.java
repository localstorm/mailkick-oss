package co.kuznetsov.mailkick.model;

/**
 * The transport binding used to communicate with a remote A2A agent.
 *
 * <p>Only the JSON-RPC 2.0 over HTTP(S) binding is currently supported. Each value carries a
 * wire value so the config XML can name the transport, and additional bindings (gRPC,
 * HTTP+JSON/REST) can be added later without breaking the config schema.
 */
public enum A2aTransport {

    /** JSON-RPC 2.0 over HTTP(S) — the A2A reference binding. */
    JSON_RPC("jsonrpc");

    private final String wireValue;

    A2aTransport(String wireValue) {
        this.wireValue = wireValue;
    }

    /**
     * Returns the value used in the config XML {@code transport} attribute.
     *
     * @return the wire value (e.g. {@code "jsonrpc"})
     */
    public String getWireValue() {
        return wireValue;
    }

    /**
     * Resolves a transport from its config wire value.
     *
     * @param value the raw config value, may be {@code null} or blank
     * @return the matching transport, or {@code null} when unknown
     */
    public static A2aTransport fromWireValue(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        for (A2aTransport transport : values()) {
            if (transport.wireValue.equalsIgnoreCase(value.trim())) {
                return transport;
            }
        }
        return null;
    }
}
