package com.gogo.travel.agent.tools;

import com.gogo.travel.agent.context.AgentHandoffRequest;
import com.gogo.travel.agent.context.AgentHandoffTrace;
import com.gogo.travel.agent.context.AgentRuntimeContextData;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Creates a typed business handoff request for MasterAgent to dispatch to an allowed subagent. */
@Component
public class AgentHandoffTools {

    private static final Logger log = LoggerFactory.getLogger(AgentHandoffTools.class);

    @Tool(name = "request_agent_handoff", description = "将当前任务交给另一个专业子智能体，由主协调智能体完成调度。" +
                                                        "target_agent 仅可为 itinerary_plan_agent、itinerary_manage_agent、booking_agent、info_agent。" +
                                                        "将方案引用、差旅单号、已核实事实和待补事项合并写入 handoff_context；没有的内容省略。" +
                                                        "本工具不执行目标任务；调用后必须停止当前任务，并将返回的 AGENT_HANDOFF_REQUEST 原样作为最终回复交回调用方。")
    public String requestAgentHandoff(
            RuntimeContext runtimeContext,
            @ToolParam(name = "target_agent", description = "目标 Agent：itinerary_plan_agent / itinerary_manage_agent / booking_agent / info_agent")
            String targetAgent,
            @ToolParam(name = "task", description = "交给目标 Agent 完成的具体动作及用户原始意图")
            String task,
            @ToolParam(name = "handoff_context", description = "可选上下文，合并方案引用、差旅单号、已核实事实和待补事项；没有则传空字符串", required = false)
            String handoffContext) {
        if (runtimeContext == null) {
            throw new IllegalStateException("无法创建 Agent 交接：缺少本轮运行上下文");
        }
        if (targetAgent == null || !AgentHandoffRequest.ALLOWED_TARGETS.contains(targetAgent.trim())) {
            throw new IllegalArgumentException("不支持的交接目标；目标必须来自允许的 Agent 列表");
        }
        if (task == null || task.isBlank()) {
            throw new IllegalArgumentException("交接任务不能为空");
        }

        AgentHandoffTrace previousTrace = runtimeContext.get(AgentHandoffTrace.class);
        int previousHopCount = previousTrace != null ? previousTrace.hopCount() : 0;
        if (previousHopCount >= AgentHandoffTrace.MAX_HOPS_PER_REQUEST) {
            throw new IllegalStateException("本轮跨智能体委托次数已达到上限，请向用户说明当前无法继续自动转交");
        }
        runtimeContext.put(AgentHandoffTrace.class, new AgentHandoffTrace(previousHopCount + 1));

        log.info("Creating agent handoff request for {} with task {}", targetAgent, task);
        AgentHandoffRequest request = new AgentHandoffRequest(
                targetAgent.trim(), task.trim(), normalize(handoffContext));
        AgentRuntimeContextData contextData = runtimeContext.get(AgentRuntimeContextData.class);
        if (contextData != null) {
            contextData.setAgentHandoffRequest(request);
        }
        return request.toProtocolJson();
    }

    private String normalize(String value) {
        return value != null && !value.isBlank() ? value.trim() : "";
    }
}
