package com.gogo.travel.agent.middleware;

import com.gogo.travel.agent.context.MultiIntentPlan;
import com.gogo.travel.agent.session.MultiIntentPlanSessionStore;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.Task;
import io.agentscope.core.state.TaskContextState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Seeds ASJ's persisted task list with the fixed multi-intent plan for the first MasterAgent call. */
@Component
public class MultiIntentPlanMiddleware implements MiddlewareBase {

    private static final Logger logger = LoggerFactory.getLogger(MultiIntentPlanMiddleware.class);

    private final MultiIntentPlanSessionStore planStore;

    public MultiIntentPlanMiddleware(MultiIntentPlanSessionStore planStore) {
        this.planStore = planStore;
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                    Function<AgentInput, Flux<AgentEvent>> next) {
        if (ctx == null || agent == null || !"MasterAgent".equals(agent.getName())) {
            return next.apply(input);
        }

        AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
        TaskContextState tasksContext = state != null ? state.getTasksContext() : null;
        if (tasksContext == null) {
            logger.warn("[MULTI_INTENT_PLAN] AgentState 未提供任务列表，跳过预置 sessionId={}", ctx.getSessionId());
            return next.apply(input);
        }

        MultiIntentPlan plan = ctx.get(MultiIntentPlan.class);
        if (plan == null) {
            planStore.prepareContinuation(ctx.getUserId(), ctx.getSessionId(), tasksContext.getTasks());
            return next.apply(input);
        }

        List<Task> tasks = plan.steps().stream()
                .map(step -> Task.builder()
                        .subject(step.name() + "；处理方：" + step.targetAgentId() + "；"
                                + step.description() + " 预期结果：" + step.expectedOutcome())
                        .description(step.description() + " 预期结果：" + step.expectedOutcome())
                        .state(Task.State.PENDING)
                        .metadata(Map.of("multiIntentPlan", true,
                                "displayName", step.name(),
                                "targetAgentId", step.targetAgentId(),
                                "expectedOutcome", step.expectedOutcome()))
                        .build())
                .toList();
        planStore.markPlan(ctx.getUserId(), ctx.getSessionId());
        tasksContext.tasksMutable().clear();
        tasksContext.tasksMutable().addAll(tasks);
        logger.info("[MULTI_INTENT_PLAN] 已将预识别任务写入 AgentState sessionId={}, taskCount={}",
                ctx.getSessionId(), tasks.size());
        return next.apply(input);
    }
}
