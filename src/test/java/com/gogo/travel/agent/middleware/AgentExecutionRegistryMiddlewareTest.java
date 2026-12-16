package com.gogo.travel.agent.middleware;

import com.gogo.travel.agent.IntentRecognitionAgent;
import com.gogo.travel.agent.QueryRewritingAgent;
import com.gogo.travel.agent.intent.IntentRecognitionRouter;
import com.gogo.travel.agent.context.AgentRuntimeContextFactory;
import com.gogo.travel.agent.registry.AgentExecutionRegistry;
import com.gogo.travel.agent.registry.SseEmitterRegistry;
import com.gogo.travel.agent.service.ChatAgentExecutor;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ChatResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionRegistryMiddlewareTest {

    private final AgentExecutionRegistry registry = new AgentExecutionRegistry();
    private final AgentExecutionRegistryMiddleware middleware = new AgentExecutionRegistryMiddleware(registry);
    private final RuntimeContext context = AgentRuntimeContextFactory.create("user", "chat");

    @Test
    void oldSubscriptionCleanupPreservesNewCallOnSameAgent() {
        Agent agent = mock(Agent.class);
        var events = middleware.onAgent(agent, context, new AgentInput(List.of()), input -> Flux.never());
        assertNull(registry.getLocalAgent("chat"));
        var oldCall = events.subscribe();
        assertTrue(registry.interruptLocal("chat"));
        var newCall = events.subscribe();
        try {
            oldCall.dispose();
            assertSame(agent, registry.getLocalAgent("chat"));
            assertTrue(registry.interruptLocal("chat"));
            verify(agent, times(2)).interrupt();
        } finally {
            newCall.dispose();
        }
        assertNull(registry.getLocalAgent("chat"));
    }

    @ParameterizedTest
    @ValueSource(strings = {QueryRewritingAgent.NAME, IntentRecognitionAgent.NAME})
    void analysisAgentReceivesChatContextAndRespondsToInterrupt(String agentName) throws Exception {
        Model model = mock(Model.class);
        Sinks.One<ChatResponse> nextChunk = Sinks.one();
        when(model.stream(anyList(), isNull(), isNull())).thenReturn(Flux.deferContextual(view -> {
            assertSame(context, view.get(AgentBase.RUNTIME_CONTEXT_KEY));
            return nextChunk.asMono();
        }));
        SseEmitterRegistry emitters = mock(SseEmitterRegistry.class);
        var logger = new AgentExecutionLoggerMiddleware();
        var progress = new ProgressNotifierMiddleware(emitters);
        Agent agent = QueryRewritingAgent.NAME.equals(agentName)
                ? new QueryRewritingAgent(model, logger, progress, middleware)
                : new IntentRecognitionAgent(model, mock(IntentRecognitionRouter.class), logger, progress, middleware);
        var result = ChatAgentExecutor.callAgent(agent, List.of(), context).toFuture();
        try {
            verify(emitters).get("chat");
            assertSame(agent, registry.getLocalAgent("chat"));
            assertTrue(registry.interruptLocal("chat"));
            nextChunk.tryEmitValue(ChatResponse.builder().build());
            assertEquals(GenerateReason.INTERRUPTED, result.get(2, TimeUnit.SECONDS).getGenerateReason());
        } finally {
            result.cancel(true);
        }
    }
}
