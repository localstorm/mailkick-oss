package co.kuznetsov.mailkick.model;

/**
 * Configuration for a single remote A2A agent that MailKick can delegate to.
 *
 * <p>The agent is addressed by a unique {@code name} (the {@code a2a-delegate} tool argument)
 * and reached through a JSON-RPC endpoint {@code url}. The {@code transport} and {@code version}
 * describe the wire format so that servers with different A2A requirements can be supported
 * without changing the tool contract.
 */
public final class A2aAgent {

    private String name;
    private String url;
    private A2aTransport transport = A2aTransport.JSON_RPC;
    private A2aVersion version = A2aVersion.V0_3;
    private String token;

    /**
     * Returns the unique agent name used to reference this agent.
     *
     * @return the agent name
     */
    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    /**
     * Returns the JSON-RPC endpoint URL (any required credential token may be embedded).
     *
     * @return the endpoint URL
     */
    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    /**
     * Returns the transport binding to use when contacting this agent.
     *
     * @return the transport, never {@code null}
     */
    public A2aTransport getTransport() {
        return transport;
    }

    public void setTransport(A2aTransport transport) {
        this.transport = transport;
    }

    /**
     * Returns the A2A wire-format version this agent speaks.
     *
     * @return the version, never {@code null}
     */
    public A2aVersion getVersion() {
        return version;
    }

    public void setVersion(A2aVersion version) {
        this.version = version;
    }

    /**
     * Returns the optional bearer token to send as {@code Authorization} / {@code X-API-Key}.
     *
     * @return the token, or {@code null} when not configured
     */
    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }
}
