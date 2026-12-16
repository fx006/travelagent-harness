package com.gogo.travel.agent.session;

import com.gogo.travel.agent.context.MultiIntentPlan;
import com.gogo.travel.agent.middleware.MultiIntentPlanMiddleware;
import com.gogo.travel.agent.state.AgentScopedAgentStateStore;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.builtin.TodoTools;
import reactor.core.publisher.Flux;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.Task;
import io.agentscope.core.state.TaskContextState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MultiIntentPlanSessionStoreTest {

    private static final String USER_ID = "user-1";
    private static final String SESSION_ID = "session-1";
    private static final String STATE_KEY = "agent_state";

    private AgentStateStore stateStore;
    private MultiIntentPlanSessionStore store;

    @BeforeEach
    void setUp() {
        stateStore = mock(AgentStateStore.class);
        store = new MultiIntentPlanSessionStore(stateStore);
    }

    @Test
    void shouldReturnFalseWhenMasterAgentStateDoesNotExist() {
        when(stateStore.get(eq(USER_ID), eq("agent:MasterAgent:" + SESSION_ID),
                eq(STATE_KEY), eq(AgentState.class))).thenReturn(Optional.empty());

        assertFalse(store.hasOngoingPlan(USER_ID, SESSION_ID));
    }

    @Test
    void shouldReturnTrueWhenAtLeastOneTaskIsUnfinished() {
        AgentState state = stateWithTasks(
                Task.State.COMPLETED,
                Task.State.IN_PROGRESS);
        when(stateStore.get(eq(USER_ID), eq("agent:MasterAgent:" + SESSION_ID),
                eq(STATE_KEY), eq(AgentState.class))).thenReturn(Optional.of(state));

        assertTrue(store.hasOngoingPlan(USER_ID, SESSION_ID));
    }

    @Test
    void shouldReturnFalseWhenAllTasksAreCompleted() {
        AgentState state = stateWithTasks(Task.State.COMPLETED, Task.State.COMPLETED);
        when(stateStore.get(eq(USER_ID), eq("agent:MasterAgent:" + SESSION_ID),
                eq(STATE_KEY), eq(AgentState.class))).thenReturn(Optional.of(state));

        assertFalse(store.hasOngoingPlan(USER_ID, SESSION_ID));
    }

    @Test
    void shouldUseMasterAgentStateNamespace() {
        when(stateStore.get(eq(USER_ID), eq("agent:MasterAgent:" + SESSION_ID),
                eq(STATE_KEY), eq(AgentState.class))).thenReturn(Optional.empty());

        store.hasOngoingPlan(USER_ID, SESSION_ID);

        verify(stateStore).get(eq(USER_ID), eq("agent:MasterAgent:" + SESSION_ID),
                eq(STATE_KEY), eq(AgentState.class));
    }

    @Test
    void shouldReturnFalseWhenUserOrSessionIdIsBlank() {
        assertFalse(store.hasOngoingPlan(null, SESSION_ID));
        assertFalse(store.hasOngoingPlan(USER_ID, "  "));
        verifyNoInteractions(stateStore);
    }

    @Test
    void shouldContinueSeededPlanAfterTodoWriteRenamesEveryTask() {
        var database = new InMemoryAgentStateStore();
        var master = new AgentScopedAgentStateStore(database, "MasterAgent");
        var plans = new MultiIntentPlanSessionStore(database);
        var middleware = new MultiIntentPlanMiddleware(plans);
        var ctx = RuntimeContext.builder().userId(USER_ID).sessionId(SESSION_ID).build();
        AgentState state = stateWithTasks();
        ctx.setAgentState(state);
        ctx.put(MultiIntentPlan.class, new MultiIntentPlan("出差", "", "", List.of(
                new MultiIntentPlan.Step("查天气", "查询天气", "预报", "info_agent"),
                new MultiIntentPlan.Step("订车票", "预订车票", "订单", "booking_agent"))));
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("MasterAgent");
        middleware.onAgent(agent, ctx, new AgentInput(List.of()), input -> Flux.empty()).blockLast();

        var todos = new TodoTools();
        todos.todoWrite(List.of(new TodoTools.TodoItem("已取得天气预报", "completed", null),
                new TodoTools.TodoItem("预订返程车票", "in_progress", null)), state);
        master.save(USER_ID, SESSION_ID, STATE_KEY, state);
        assertTrue(new MultiIntentPlanSessionStore(database).hasOngoingPlan(USER_ID, SESSION_ID));

        todos.todoWrite(List.of(new TodoTools.TodoItem("返程票已订好", "completed", null)), state);
        master.save(USER_ID, SESSION_ID, STATE_KEY, state);
        assertFalse(plans.hasOngoingPlan(USER_ID, SESSION_ID));

        plans.clearPlan(USER_ID, SESSION_ID);
        todos.todoWrite(List.of(new TodoTools.TodoItem("普通待办", "pending", null)), state);
        master.save(USER_ID, SESSION_ID, STATE_KEY, state);
        assertFalse(plans.hasOngoingPlan(USER_ID, SESSION_ID));
    }

    @Test
    void shouldMigrateLegacyPlanBeforeFirstContinuationRewritesTasks() {
        var database = new InMemoryAgentStateStore();
        var master = new AgentScopedAgentStateStore(database, "MasterAgent");
        var plans = new MultiIntentPlanSessionStore(database);
        AgentState legacy = stateWithTasks(Task.State.PENDING);
        plans.prepareContinuation(USER_ID, SESSION_ID, legacy.getTasksContext().getTasks());
        new TodoTools().todoWrite(List.of(new TodoTools.TodoItem("新标题", "pending", null)), legacy);
        master.save(USER_ID, SESSION_ID, STATE_KEY, legacy);
        assertTrue(plans.hasOngoingPlan(USER_ID, SESSION_ID));
    }

    private static AgentState stateWithTasks(Task.State... states) {
        List<Task> tasks = java.util.stream.IntStream.range(0, states.length)
                .mapToObj(i -> Task.builder().subject("任务 " + i).description("任务描述 " + i).state(states[i])
                        .metadata(Map.of("multiIntentPlan", true)).build())
                .toList();
        return AgentState.builder()
                .userId(USER_ID)
                .sessionId(SESSION_ID)
                .tasksContext(new TaskContextState(tasks))
                .build();
    }
}
