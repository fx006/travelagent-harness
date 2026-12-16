package com.gogo.travel.agent.middleware;

import com.gogo.travel.agent.circuitbreaker.CircuitBreakStore;
import com.gogo.travel.agent.circuitbreaker.CircuitBreakerProperties;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ToolSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** Opens a per-tool circuit and hides unavailable tools from subsequent model reasoning. */
public class ToolCircuitBreakerMiddleware implements MiddlewareBase {

    public static final String TOOL_CIRCUIT_BREAKER_GROUP = "tool_circuit_breaker_group";
    private static final Logger logger = LoggerFactory.getLogger(ToolCircuitBreakerMiddleware.class);
    private static final String ERROR_PREFIX = "Tool execution failed";

    private final CircuitBreakerProperties properties;
    private final CircuitBreakStore failureStore;
    private final Set<String> monitoredToolNames;
    private final Map<String, StringBuilder> resultTextByCall = new ConcurrentHashMap<>();

    public ToolCircuitBreakerMiddleware(CircuitBreakerProperties properties, CircuitBreakStore failureStore) {
        this.properties = properties;
        this.failureStore = failureStore;
        this.monitoredToolNames = properties.parseMonitoredToolNames();
        logger.info("[ToolCB] 初始化完成 enabled={}, monitoredToolNames={}, failureThreshold={}, redisKeyPrefix={}",
                properties.isEnabled(), monitoredToolNames, properties.getFailureThreshold(), properties.getRedisKeyPrefix());
    }

    @Override
    public int order() {
        return 90;
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (!properties.isEnabled()) {
            return next.apply(input);
        }
        List<ToolSchema> tools = input.tools() == null ? List.of() : input.tools();
        List<ToolSchema> available = tools.stream().filter(schema -> {
            String name = schema.getName();
            return !monitoredToolNames.contains(name)
                    || !failureStore.isOpen(name)
                    || failureStore.isCooldownExpired(name);
        }).toList();
        return next.apply(new ReasoningInput(input.messages(), available, input.options()));
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        if (!properties.isEnabled()) {
            return next.apply(input);
        }
        List<ToolUseBlock> calls = input.toolCalls();
        if (calls != null) {
            calls.stream().filter(call -> monitoredToolNames.contains(call.getName()))
                    .forEach(call -> resultTextByCall.put(call.getId(), new StringBuilder()));
        }
        return next.apply(input).doOnNext(event -> {
            if (event instanceof ToolResultTextDeltaEvent delta) {
                StringBuilder result = resultTextByCall.get(delta.getToolCallId());
                if (result != null && delta.getDelta() != null) {
                    result.append(delta.getDelta());
                }
            } else if (event instanceof ToolResultEndEvent ended) {
                StringBuilder result = resultTextByCall.remove(ended.getToolCallId());
                ToolUseBlock call = calls == null ? null : calls.stream()
                        .filter(candidate -> java.util.Objects.equals(candidate.getId(), ended.getToolCallId()))
                        .findFirst().orElse(null);
                if (result != null && call != null) {
                    recordResult(call.getName(), result.toString());
                }
            }
        });
    }

    private void recordResult(String toolName, String result) {
        boolean isError = result != null && result.contains(ERROR_PREFIX);
        boolean open = failureStore.isOpen(toolName);
        boolean cooldownExpired = failureStore.isCooldownExpired(toolName);
        if (open && !cooldownExpired) {
            logger.warn("[ToolCB] 冷却期内仍收到工具结果，跳过计数 toolName={}", toolName);
            return;
        }

        boolean halfOpen = open;
        if (isError) {
            if (halfOpen) {
                long cooldown = failureStore.openWithNextGeneration(toolName);
                logger.warn("[ToolCB] 半开期探测失败，重新熔断 toolName={}, cooldown={}s", toolName, cooldown);
            } else {
                long failures = failureStore.incrementFailureCount(toolName);
                if (failures >= properties.getFailureThreshold()) {
                    long cooldown = failureStore.openWithNextGeneration(toolName);
                    logger.warn("[ToolCB] 工具已熔断 toolName={}, failures={}, cooldown={}s", toolName, failures, cooldown);
                }
            }
        } else if (halfOpen) {
            failureStore.clearOpen(toolName);
            failureStore.resetFailureCount(toolName);
            logger.info("[ToolCB] 半开期探测成功，已恢复 toolName={}", toolName);
        } else if (failureStore.getFailureCount(toolName) > 0) {
            failureStore.resetFailureCount(toolName);
        }
    }
}
