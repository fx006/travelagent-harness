package com.gogo.travel.agent.session.record;

/** A compact result from a subagent that was continued outside MasterAgent. */
public record AgentExecutionSummary(
        String agentName,
        String userMessage,
        String result,
        String generateReason,
        long recordedAtEpochMillis) {
}
