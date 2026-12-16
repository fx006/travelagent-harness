package com.gogo.travel.agent.session;

import com.gogo.travel.agent.state.AgentScopedAgentStateStore;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.Task;
import io.agentscope.core.state.TaskContextState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/** Reads and clears the multi-intent task list persisted in MasterAgent's AgentState. */
@Component
public class MultiIntentPlanSessionStore {

    private static final Logger logger = LoggerFactory.getLogger(MultiIntentPlanSessionStore.class);
    private static final String AGENT_STATE_KEY = "agent_state";

    private static final String PLAN_KEY = "multi_intent_plan";

    public record PlanMarker(boolean multiIntentPlan) implements State {}

    private final AgentStateStore masterStateStore;

    public MultiIntentPlanSessionStore(AgentStateStore stateStore) {
        this.masterStateStore = new AgentScopedAgentStateStore(stateStore, "MasterAgent");
    }

    /** A continuation belongs to MasterAgent while at least one multi-intent task remains unfinished. */
    public boolean hasOngoingPlan(String userId, String sessionId) {
        if (isBlank(userId) || isBlank(sessionId)) {
            return false;
        }
        try {
            return load(userId, sessionId)
                    .map(AgentState::getTasksContext)
                    .map(TaskContextState::getTasks)
                    .filter(MultiIntentPlanSessionStore::hasUnfinishedTask)
                    .map(tasks -> hasLegacyMarker(tasks) || isMarked(userId, sessionId))
                    .orElse(false);
        } catch (Exception e) {
            logger.warn("[MultiIntentPlanSessionStore] 读取多意图任务失败, sessionId={}", sessionId, e);
            return false;
        }
    }

    public void markPlan(String userId, String sessionId) {
        masterStateStore.save(userId, sessionId, PLAN_KEY, new PlanMarker(true));
    }

    /** Preserve the identity of an existing plan before todo_write can replace its tasks. */
    public void prepareContinuation(String userId, String sessionId, List<Task> tasks) {
        if (hasUnfinishedTask(tasks)) {
            if (hasLegacyMarker(tasks) && !isMarked(userId, sessionId)) {
                markPlan(userId, sessionId);
            }
        } else if (isMarked(userId, sessionId)) {
            masterStateStore.delete(userId, sessionId, PLAN_KEY);
        }
    }

    private boolean isMarked(String userId, String sessionId) {
        return masterStateStore.get(userId, sessionId, PLAN_KEY, PlanMarker.class)
                .map(PlanMarker::multiIntentPlan).orElse(false);
    }

    private static boolean hasUnfinishedTask(List<Task> tasks) {
        return tasks.stream().anyMatch(task -> task.getState() != Task.State.COMPLETED);
    }

    private static boolean hasLegacyMarker(List<Task> tasks) {
        return tasks.stream().anyMatch(task -> task.getMetadata() != null
                && Boolean.TRUE.equals(task.getMetadata().get("multiIntentPlan")));
    }

    /** Clears stale task-list state before a request that is not a multi-intent plan. */
    public void clearPlan(String userId, String sessionId) {
        if (isBlank(userId) || isBlank(sessionId)) {
            return;
        }
        try {
            Optional<AgentState> optional = load(userId, sessionId);
            optional.ifPresent(state -> {
                TaskContextState tasksContext = state.getTasksContext();
                if (tasksContext != null && !tasksContext.getTasks().isEmpty()) {
                    tasksContext.tasksMutable().clear();
                    masterStateStore.save(userId, sessionId, AGENT_STATE_KEY, state);
                }
            });
            masterStateStore.delete(userId, sessionId, PLAN_KEY);
        } catch (Exception e) {
            logger.warn("[MultiIntentPlanSessionStore] 清除多意图任务失败, sessionId={}", sessionId, e);
        }
    }

    private Optional<AgentState> load(String userId, String sessionId) {
        return masterStateStore.get(userId, sessionId, AGENT_STATE_KEY, AgentState.class);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
