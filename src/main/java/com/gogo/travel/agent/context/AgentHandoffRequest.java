package com.gogo.travel.agent.context;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.agentscope.core.agent.RuntimeContext;

/** Business protocol for delegating a task to another supported subagent. */
public record AgentHandoffRequest(
        String targetAgent,
        String task,
        String handoffContext) {

    public static final java.util.Set<String> ALLOWED_TARGETS = java.util.Set.of(
            "itinerary_plan_agent", "itinerary_manage_agent", "booking_agent", "info_agent");

    public static AgentHandoffRequest from(RuntimeContext context) {
        if (context == null) {
            return null;
        }
        AgentHandoffRequest request = context.get(AgentHandoffRequest.class);
        if (request != null) {
            return request;
        }
        AgentRuntimeContextData contextData = context.get(AgentRuntimeContextData.class);
        return contextData != null ? contextData.getAgentHandoffRequest() : null;
    }

    public String toProtocolJson() {
        JSONObject json = new JSONObject();
        json.put("type", "AGENT_HANDOFF_REQUEST");
        json.put("target", targetAgent);
        json.put("task", task);
        json.put("handoff_context", handoffContext);
        return JSON.toJSONString(json);
    }
}
