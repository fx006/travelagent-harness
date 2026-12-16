package com.gogo.travel.agent.middleware;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.function.Function;

/** Logs the key stages of an AgentScope 2.0 agent execution. */
public class AgentExecutionLoggerMiddleware implements MiddlewareBase {

    private static final Logger logger = LoggerFactory.getLogger(AgentExecutionLoggerMiddleware.class);

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                   Function<AgentInput, Flux<AgentEvent>> next) {
        String name = agent != null ? agent.getName() : "unknown";
        logger.info("[AGENT][{}] 开始执行, 输入消息数={}", name, input.msgs() == null ? 0 : input.msgs().size());
        return next.apply(input).doOnNext(event -> {
            if (event instanceof AgentResultEvent result && result.getResult() != null) {
                logger.info("[AGENT][{}] 执行结果长度={}", name, result.getResult().getTextContent().length());
            }
        }).doFinally(signal -> logger.info("[AGENT][{}] 执行结束, signal={}", name, signal));
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        String name = agent != null ? agent.getName() : "unknown";
        logger.info("[AGENT][{}] Reasoning 输入消息数={}", name, input.messages() == null ? 0 : input.messages().size());
        if (logger.isDebugEnabled()) {
            logMessages(input.messages(), name);
        }
        return next.apply(input);
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        String name = agent != null ? agent.getName() : "unknown";
        List<ToolUseBlock> calls = input.toolCalls();
        if (calls != null) {
            calls.forEach(call -> logger.info("[AGENT][{}] 调用工具 toolName={}, toolUseId={}", name,
                    call.getName(), call.getId()));
        }
        return next.apply(input).doOnNext(event -> {
            if (event instanceof ToolCallStartEvent call) {
                logger.debug("[AGENT][{}] ToolCallStart toolName={}, toolUseId={}", name,
                        call.getToolCallName(), call.getToolCallId());
            }
        });
    }

    private void logMessages(List<Msg> messages, String agentName) {
        if (messages == null) {
            return;
        }
        for (int i = 0; i < messages.size(); i++) {
            Msg msg = messages.get(i);
            logger.debug("[AGENT][{}] msg[{}] role={} content={}",
                    agentName, i, msg.getRole(), render(msg));
        }
    }

    private String render(Msg msg) {
        List<ContentBlock> blocks = msg.getContent();
        if (blocks == null || blocks.isEmpty()) {
            return msg.getTextContent() == null ? "" : msg.getTextContent();
        }
        StringBuilder out = new StringBuilder();
        for (ContentBlock block : blocks) {
            if (block instanceof TextBlock text) {
                out.append(text.getText());
            } else if (block instanceof ToolUseBlock use) {
                out.append("[tool_use name=").append(use.getName()).append(", input=").append(use.getInput()).append(']');
            } else if (block instanceof ToolResultBlock result) {
                out.append("[tool_result id=").append(result.getId()).append(", output=").append(result.getOutput()).append(']');
            } else {
                out.append(block);
            }
            out.append('\n');
        }
        return out.toString();
    }
}
