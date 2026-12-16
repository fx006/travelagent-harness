package com.gogo.travel.agent;

import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.RunControl;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.interruption.InterruptSource;
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

/**
 * Adds the AgentScope 2.0 onAgent middleware stage to lightweight AgentBase agents.
 */
public abstract class MiddlewareAgentBase extends AgentBase {

    private final List<MiddlewareBase> middlewares;

    protected MiddlewareAgentBase(String name, String description,
                                  List<MiddlewareBase> middlewares) {
        super(name, description);
        this.middlewares = middlewares.stream()
                .sorted(Comparator.comparingInt(MiddlewareBase::order))
                .toList();
    }

    public final Mono<Msg> call(List<Msg> messages, RuntimeContext context) {
        return callInternal(messages, context, this::doCall);
    }

    // Each analysis agent is a prototype. ASJ tracks its interruptible run under this key.
    @Override
    protected final Object callSerializationKey(RuntimeContext context) {
        return getAgentId();
    }

    @Override
    protected final RunControl beforeAgentExecution(List<Msg> messages, RuntimeContext context, RunControl run) {
        return run;
    }

    @Override
    protected final Mono<Void> checkInterruptedAsync() {
        return Mono.deferContextual(view -> {
            RunControl run = view.get(CALL_SCOPE_KEY);
            return run.interruption().isInterrupted()
                    ? Mono.error(new InterruptedException(getName()))
                    : Mono.empty();
        });
    }

    @Override
    public final void interrupt() {
        interruptRunning(getAgentId(), InterruptSource.USER, null);
    }

    @Override
    protected final Mono<Msg> callInternal(List<Msg> messages, RuntimeContext context,
                                           Function<List<Msg>, Mono<Msg>> next) {
        Function<AgentInput, Flux<AgentEvent>> chain = input -> next.apply(input.msgs())
                .<AgentEvent>map(AgentResultEvent::new).flux();
        for (int i = middlewares.size() - 1; i >= 0; i--) {
            MiddlewareBase middleware = middlewares.get(i);
            Function<AgentInput, Flux<AgentEvent>> downstream = chain;
            chain = input -> middleware.onAgent(this, context, input, downstream);
        }
        Function<AgentInput, Flux<AgentEvent>> onAgent = chain;
        return super.callInternal(messages, context, input -> onAgent.apply(new AgentInput(input))
                .ofType(AgentResultEvent.class)
                .last()
                .map(AgentResultEvent::getResult));
    }
}
