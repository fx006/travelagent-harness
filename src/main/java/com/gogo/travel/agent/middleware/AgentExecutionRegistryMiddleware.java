package com.gogo.travel.agent.middleware;

import com.gogo.travel.agent.registry.AgentExecutionRegistry;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.function.Function;

import static com.gogo.travel.agent.context.AgentRuntimeContextFactory.chatSessionId;

/** Registers active AgentScope 2.0 calls so interruption can stop nested agents. */
@Component
public class AgentExecutionRegistryMiddleware implements MiddlewareBase {

    private final AgentExecutionRegistry executionRegistry;

    public AgentExecutionRegistryMiddleware(AgentExecutionRegistry executionRegistry) {
        this.executionRegistry = executionRegistry;
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                   Function<AgentInput, Flux<AgentEvent>> next) {
        String sessionId = chatSessionId(ctx);
        if (sessionId == null || agent == null) {
            return next.apply(input);
        }
        return Flux.using(() -> executionRegistry.register(sessionId, agent, ctx),
                registration -> next.apply(input), Runnable::run);
    }
}
