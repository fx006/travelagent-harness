package com.gogo.travel.agent.registry;

import com.gogo.travel.agent.middleware.AgentExecutionRegistryMiddleware;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.HarnessAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 本地 Agent 执行注册表。
 *
 * <p>{@link AgentExecutionRegistryMiddleware} 为每次订阅注册一次执行。嵌套的子 Agent
 * 与 Master 归属同一聊天，各自使用执行时的 RuntimeContext 响应中断。</p>
 *
 * @author Hollis
 */
@Component
public class AgentExecutionRegistry {

    private static final Logger logger = LoggerFactory.getLogger(AgentExecutionRegistry.class);

    private record RunningCall(Agent agent, RuntimeContext context, long registeredAt) {}

    private final Map<String, List<RunningCall>> localCalls = new HashMap<>();

    /** Returns a cleanup action that owns only this subscription's registration. */
    public synchronized Runnable register(String sessionId, Agent agent, RuntimeContext context) {
        Agent running = agent instanceof HarnessAgent harness ? harness.getDelegate() : agent;
        RunningCall call = new RunningCall(running, context, System.currentTimeMillis());
        localCalls.computeIfAbsent(sessionId, key -> new ArrayList<>()).add(call);
        return () -> unregister(sessionId, call);
    }

    private synchronized void unregister(String sessionId, RunningCall registration) {
        List<RunningCall> calls = localCalls.get(sessionId);
        if (calls != null) {
            calls.removeIf(call -> call == registration);
            if (calls.isEmpty()) {
                localCalls.remove(sessionId);
            }
        }
    }

    public synchronized Agent getLocalAgent(String sessionId) {
        List<RunningCall> calls = localCalls.get(sessionId);
        return calls == null ? null : calls.getFirst().agent();
    }

    private synchronized List<RunningCall> takeCalls(String sessionId, long broadcastTime) {
        List<RunningCall> calls = localCalls.get(sessionId);
        if (calls == null) {
            return List.of();
        }
        List<RunningCall> interrupted = calls.stream()
                .filter(call -> call.registeredAt() <= broadcastTime)
                .toList();
        calls.removeIf(call -> call.registeredAt() <= broadcastTime);
        if (calls.isEmpty()) {
            localCalls.remove(sessionId);
        }
        return interrupted;
    }

    /**
     * 本地优雅中断指定 session 的所有 Agent（无时序校验，用于本地直接调用）。
     *
     * @return true 表示本地命中并执行了 interrupt；false 表示本地没有该 session 的执行实例。
     */
    public boolean interruptLocal(String sessionId) {
        return interruptLocal(sessionId, Long.MAX_VALUE);
    }

    /**
     * 本地优雅中断指定 session 的所有 Agent，带广播时序校验。
     *
     * <p>当 {@code broadcastTime} 早于本地 Agent 的注册时间时，说明该 Agent 是在
     * 中断广播发出之后才启动的新执行流，不应被中断，从而避免
     * {@code interruptPrevious} 的异步广播回环误杀新 Agent。</p>
     *
     * @param sessionId     会话 ID
     * @param broadcastTime 中断广播发出的时间戳（毫秒）；传 {@link Long#MAX_VALUE} 表示不做时序过滤
     * @return true 表示本地命中并执行了 interrupt
     */
    public boolean interruptLocal(String sessionId, long broadcastTime) {
        boolean interrupted = false;
        for (RunningCall call : takeCalls(sessionId, broadcastTime)) {
            Agent agent = call.agent();
            RuntimeContext ctx = call.context();
            try {
                if (agent instanceof ReActAgent react && ctx != null) {
                    // ReActAgent 使用本轮加载的状态版本，在处理中断时保存会话。
                    react.interrupt(ctx);
                } else {
                    agent.interrupt();
                }
                logger.info("[EXEC_REGISTRY] 优雅中断 session={} 的 Agent: {}", sessionId, agent.getName());
                interrupted = true;
            } catch (Exception e) {
                logger.error("[EXEC_REGISTRY] 本地中断 Agent 失败 session={} agent={}", sessionId, agent.getName(), e);
            }
        }
        return interrupted;
    }

}
