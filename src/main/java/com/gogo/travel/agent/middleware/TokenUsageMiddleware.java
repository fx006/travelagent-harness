package com.gogo.travel.agent.middleware;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/** Accumulates model token usage across every model call made by the agent. */
public class TokenUsageMiddleware implements MiddlewareBase {

    private static final Logger logger = LoggerFactory.getLogger(TokenUsageMiddleware.class);
    private final AtomicLong inputTokens = new AtomicLong();
    private final AtomicLong outputTokens = new AtomicLong();

    @Override
    public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext ctx, ModelCallInput input,
                                        Function<ModelCallInput, Flux<AgentEvent>> next) {
        return next.apply(input).doOnNext(event -> {
            if (event instanceof ModelCallEndEvent end) {
                accumulate(end.getUsage());
            }
        });
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx,
                                    io.agentscope.core.middleware.AgentInput input,
                                    Function<io.agentscope.core.middleware.AgentInput, Flux<AgentEvent>> next) {
        return next.apply(input).doFinally(signal -> logger.info(
                "[TOKEN_USAGE] {} 执行结束, 输入tokens={}, 输出tokens={}, 总计tokens={}",
                agent != null ? agent.getName() : "unknown", inputTokens.get(), outputTokens.get(),
                inputTokens.get() + outputTokens.get()));
    }

    private void accumulate(ChatUsage usage) {
        if (usage != null) {
            inputTokens.addAndGet(usage.getInputTokens());
            outputTokens.addAndGet(usage.getOutputTokens());
        }
    }
}
