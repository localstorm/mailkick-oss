package co.kuznetsov.mailkick.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration for the Agent-to-Agent (A2A) delegation feature.
 *
 * <p>When configured, MailKick can delegate text inputs to remote A2A agents (e.g. Agent Zero)
 * by name. Each agent is keyed by a unique name and carries its endpoint URL, transport,
 * wire-format version, and optional token.
 */
public final class A2aConfig {

    private Map<String, A2aAgent> agents = new LinkedHashMap<>();

    /**
     * Returns the map of agent name to agent configuration.
     *
     * @return the agents map, never {@code null}
     */
    public Map<String, A2aAgent> getAgents() {
        return agents;
    }

    public void setAgents(Map<String, A2aAgent> agents) {
        this.agents = agents;
    }

    /**
     * Returns the agent configuration for the given name, or {@code null} when unknown.
     *
     * @param name the agent name to look up
     * @return the matching agent, or {@code null}
     */
    public A2aAgent getAgent(String name) {
        return agents.get(name);
    }

    /**
     * Returns {@code true} when at least one agent is configured.
     *
     * @return {@code true} when delegation is available
     */
    public boolean isEnabled() {
        return agents != null && !agents.isEmpty();
    }
}
