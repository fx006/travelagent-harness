package com.gogo.travel.agent.session;

import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.core.agent.RuntimeContext;

/**
 * @author Hollis
 */
public class AgentSession {

    private final String sessionId;
    private final HarnessAgent agent;
    private final String pendingToolUseId;
    private final RuntimeContext runtimeContext;

    public AgentSession(String sessionId, HarnessAgent agent, String pendingToolUseId, RuntimeContext runtimeContext) {
        this.sessionId = sessionId;
        this.agent = agent;
        this.pendingToolUseId = pendingToolUseId;
        this.runtimeContext = runtimeContext;
    }

    public String getSessionId() {
        return sessionId;
    }

    public HarnessAgent getAgent() {
        return agent;
    }

    public String getPendingToolUseId() {
        return pendingToolUseId;
    }

    public RuntimeContext getRuntimeContext() {
        return runtimeContext;
    }
}
