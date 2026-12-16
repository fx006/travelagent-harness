package com.gogo.travel.agent.session.record;

import io.agentscope.core.state.State;

/**
 * 会话当前活跃 Agent 的持久化状态。
 *
 * <p>作为 {@link State} 实现，用于通过 AgentScope 2 {@link io.agentscope.core.state.AgentStateStore}
 * 在 MySQL 中保存当前会话正在使用的 Agent 名称及其 AgentScope session ID，
 * 以支持集群环境下恢复同一个子 Agent 会话。</p>
 *
 * @author Hollis
 */
public record ActiveAgentState(String agentName, String agentSessionId) implements State {
}
