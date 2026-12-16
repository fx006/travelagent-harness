package com.gogo.travel.agent.session;

import com.gogo.travel.agent.session.record.AgentExecutionSummary;
import com.gogo.travel.agent.state.AgentScopedAgentStateStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.VersionedState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Appends local subagent execution summaries to MasterAgent's persisted conversation context.
 */
@Component
public class AgentExecutionSummaryStore {

    private static final Logger logger = LoggerFactory.getLogger(AgentExecutionSummaryStore.class);
    private static final String AGENT_STATE_KEY = "agent_state";
    private static final int MAX_SAVE_ATTEMPTS = 5;

    private final AgentStateStore masterStateStore;

    public AgentExecutionSummaryStore(AgentStateStore stateStore) {
        this.masterStateStore = new AgentScopedAgentStateStore(stateStore, "MasterAgent");
    }

    public void append(String userId, String sessionId, AgentExecutionSummary summary) {
        if (isBlank(userId) || isBlank(sessionId) || summary == null) {
            return;
        }
        try {
            Msg summaryMessage = buildSummaryMessage(summary);
            logger.info("[AgentExecutionSummaryStore] 追加摘要 sessionId={} , summary={}", sessionId, summaryMessage);
            for (int attempt = 1; attempt <= MAX_SAVE_ATTEMPTS; attempt++) {
                VersionedState<AgentState> versioned = masterStateStore.getVersioned(
                        userId, sessionId, AGENT_STATE_KEY, AgentState.class);
                AgentState masterState = versioned.value();
                if (masterState == null) {
                    masterState = AgentState.builder()
                            .userId(userId)
                            .sessionId(sessionId)
                            .build();
                }

                if (containsSummary(masterState, summaryMessage)) {
                    return;
                }
                masterState.contextMutable().add(summaryMessage);

                long version = masterStateStore.saveIfVersion(
                        userId, sessionId, AGENT_STATE_KEY, masterState, versioned.version());
                if (version != AgentStateStore.UNVERSIONED || !masterStateStore.supportsVersioning()) {
                    return;
                }
            }
            logger.warn("[AgentExecutionSummaryStore] 追加摘要时持续发生状态版本冲突 sessionId={}", sessionId);
        } catch (Exception e) {
            logger.error("[AgentExecutionSummaryStore] 保存子 Agent 摘要失败 sessionId={}", sessionId, e);
        }
    }

    private Msg buildSummaryMessage(AgentExecutionSummary summary) {
        String summaryId = Long.toString(summary.recordedAtEpochMillis());
        String text = "内部子智能体执行摘要（仅用于协调后续任务，不要原样回复用户）：\n"
                      + "摘要ID: " + summaryId + "\n"
                      + "Agent: " + summary.agentName() + "\n"
                      + "状态: " + summary.generateReason() + "\n"
                      + "用户请求: " + summary.userMessage() + "\n"
                      + "执行结果: " + summary.result();
        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .name("internal_subagent_execution_summary")
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private boolean containsSummary(AgentState state, Msg summaryMessage) {
        String expectedText = summaryMessage.getTextContent();
        return state.getContext().stream()
                .anyMatch(message -> "internal_subagent_execution_summary".equals(message.getName())
                                     && expectedText.equals(message.getTextContent()));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
