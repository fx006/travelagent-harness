package com.gogo.travel.agent.session;

import com.gogo.travel.agent.session.record.ReviewResultState;
import io.agentscope.core.state.AgentStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 行程审核结果的 AgentStateStore 存储。
 *
 * @author Hollis
 */
@Component
public class ReviewResultSessionStore {

    private static final Logger logger = LoggerFactory.getLogger(ReviewResultSessionStore.class);

    private static final String REVIEW_RESULT_SESSION_KEY_SUFFIX = ":review_result";

    private static final String STORE_USER_ID = "__gogo_app_state__";
    private static final String STORE_AGENT_ID = "review-result";
    private final AgentStateStore stateStore;

    public ReviewResultSessionStore(AgentStateStore stateStore) {
        this.stateStore = stateStore;
    }

    /**
     * 将审核报告 JSON 持久化到 AgentStateStore。
     *
     * @param sessionId       对话会话 ID
     * @param reviewResultJson 审核报告完整 JSON
     */
    public void save(String sessionId, String reviewResultJson) {
        try {
            stateStore.save(STORE_USER_ID, buildSessionKey(sessionId), STORE_AGENT_ID,
                    new ReviewResultState(reviewResultJson));
            logger.debug("[ReviewResultStore] 已持久化审核结果, sessionId={}", sessionId);
        } catch (Exception e) {
            logger.error("[ReviewResultStore] 持久化审核结果失败, sessionId={}", sessionId, e);
        }
    }

    /**
     * 从 AgentStateStore 加载上一轮审核报告 JSON。
     *
     * @param sessionId 对话会话 ID
     * @return 审核报告 JSON 字符串，若不存在则返回 null
     */
    public String load(String sessionId) {
        try {
            return stateStore.get(STORE_USER_ID, buildSessionKey(sessionId), STORE_AGENT_ID, ReviewResultState.class)
                    .map(ReviewResultState::reviewResultJson)
                    .orElse(null);
        } catch (Exception e) {
            logger.error("[ReviewResultStore] 加载审核结果失败, sessionId={}", sessionId, e);
            return null;
        }
    }

    private String buildSessionKey(String sessionId) {
        return sessionId + REVIEW_RESULT_SESSION_KEY_SUFFIX;
    }
}
