package com.gogo.travel.agent.context;

/** Request-scoped hop counter used to stop cyclic subagent delegation. */
public record AgentHandoffTrace(int hopCount) {

    public static final int MAX_HOPS_PER_REQUEST = 4;
}
