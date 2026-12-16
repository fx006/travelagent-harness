package com.gogo.travel.agent.session;

import com.gogo.travel.agent.session.record.ActiveAgentState;
import io.agentscope.core.state.AgentStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * @author Hollis
 */
@Component
public class ActiveAgentSessionStore {

    private static final Logger logger = LoggerFactory.getLogger(ActiveAgentSessionStore.class);

    /**
     * 用于隔离路由状态的 key 后缀。
     */
    private static final String ROUTER_SESSION_KEY_SUFFIX = ":router";

    private static final String STORE_USER_ID = "__gogo_app_state__";
    private static final String STORE_AGENT_ID = "active-agent";
    private final AgentStateStore stateStore;

    public ActiveAgentSessionStore(AgentStateStore stateStore) {
        this.stateStore = stateStore;
    }

    /**
     * 从持久化 AgentStateStore 中查询当前会话的活跃 Agent。
     *
     * <p>每次对话开始时由 {@link com.gogo.travel.controller.ChatController} 调用，
     * 确保集群环境下任意节点都能获取到最新的 activeAgent。</p>
     */
    public ActiveAgentState getActiveAgentState(String sessionId) {
        try {
            return stateStore.get(STORE_USER_ID, buildSessionKey(sessionId), STORE_AGENT_ID, ActiveAgentState.class)
                    .orElse(null);
        } catch (Exception e) {
            logger.error("[ActiveAgentSessionStore] 从 AgentStateStore 读取 activeAgent 失败, sessionId={}", sessionId, e);
            return null;
        }
    }

    /** 保存当前 Agent 名称及其实际运行所用的 AgentScope session ID。 */
    public void setActiveAgent(String sessionId, String agentName, String agentSessionId) {
        try {
            stateStore.save(STORE_USER_ID, buildSessionKey(sessionId), STORE_AGENT_ID,
                    new ActiveAgentState(agentName, agentSessionId));
            logger.debug("[ActiveAgentSessionStore] 已持久化 activeAgent, sessionId={}, agentName={}, agentSessionId={}",
                    sessionId, agentName, agentSessionId);
        } catch (Exception e) {
            logger.error("[ActiveAgentSessionStore] 持久化 activeAgent 失败, sessionId={}, agentName={}",
                    sessionId, agentName, e);
        }
    }

    private String buildSessionKey(String sessionId) {
        return sessionId + ROUTER_SESSION_KEY_SUFFIX;
    }
}
