package com.gogo.travel.agent;

import io.agentscope.core.agent.RuntimeContext;
import com.gogo.travel.agent.common.PromptLoader;
import com.gogo.travel.agent.middleware.AgentExecutionLoggerMiddleware;
import com.gogo.travel.agent.middleware.AgentExecutionRegistryMiddleware;
import com.gogo.travel.agent.middleware.MultiIntentPlanMiddleware;
import com.gogo.travel.agent.middleware.ProgressNotifierMiddleware;
import com.gogo.travel.agent.state.AgentScopedAgentStateStore;
import com.gogo.travel.agent.memory.TravelPreferenceLongTermMemoryFactory;
import com.gogo.travel.agent.tools.UserInteractionTools;
import io.agentscope.core.ReActAgent;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.core.memory.LongTermMemory;
import io.agentscope.core.memory.LongTermMemoryMode;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.tool.Toolkit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;

import java.time.Duration;
import java.util.List;

/**
 * @author Hollis
 */
@Configuration("masterAgentConfiguration")
public class MasterAgent {

    /** 主 Agent 工具执行超时（分钟） */
    private static final int TOOL_TIMEOUT_MINUTES = 15;
    /** 主 Agent 最大推理迭代次数 */
    private static final int MAX_ITERATIONS = 15;

    @Autowired
    @Qualifier("strongModel")
    private Model strongModel;
    @Autowired
    private CompactionConfig compactionConfig;
    @Autowired
    private ApplicationContext context;
    @Autowired
    private AgentExecutionLoggerMiddleware executionLoggerMiddleware;
    @Autowired
    private ProgressNotifierMiddleware progressNotifierMiddleware;
    @Autowired
    private AgentExecutionRegistryMiddleware agentExecutionRegistryMiddleware;
    @Autowired
    private AgentStateStore agentStateStore;
    @Autowired
    private TravelPreferenceLongTermMemoryFactory memoryFactory;
    @Autowired
    private MultiIntentPlanMiddleware multiIntentPlanMiddleware;

    @Bean(name = "masterAgent")
    @Scope("prototype")
    public HarnessAgent build(RuntimeContext runtimeContext) {
        return buildAgent(runtimeContext);
    }

    /** Build a MasterAgent with stateful capabilities matching the current Session. */
    public HarnessAgent buildFromSessionState(RuntimeContext runtimeContext) {
        return buildAgent(runtimeContext);
    }

    private HarnessAgent buildAgent(RuntimeContext runtimeContext) {
        String userId = runtimeContext.getUserId();
        LongTermMemory longTermMemory =
                memoryFactory != null ? memoryFactory.create(userId,20) : null;

        Toolkit toolkit = new Toolkit();
        // 支持主动向用户提问（Human-in-the-Loop）
        toolkit.registration().tool(new UserInteractionTools()).apply();

        ReActAgent.Builder agentBuilder = ReActAgent.builder()
                .name("MasterAgent")
                .description("智能差旅主智能体，负责协调行程管理、行程规划、信息查询、预订和报销服务")
                .model(strongModel)
                .toolkit(toolkit)
                .toolExecutionConfig(ExecutionConfig.builder()
                        .timeout(Duration.ofMinutes(TOOL_TIMEOUT_MINUTES))
                        .maxAttempts(3)
                        .build())
                // 返回的 HarnessAgent 默认安装 CompactionMiddleware 与 ToolResultEvictionMiddleware。
                .longTermMemory(longTermMemory)
                .longTermMemoryMode(LongTermMemoryMode.AGENT_CONTROL)
                .enableTaskList()
                .enablePendingToolRecovery(true)
                .middlewares(List.of(multiIntentPlanMiddleware, executionLoggerMiddleware, progressNotifierMiddleware,
                        agentExecutionRegistryMiddleware))
                .stateStore(new AgentScopedAgentStateStore(agentStateStore, "MasterAgent"))
                .sysPrompt(PromptLoader.load("master-agent-system.md"))
                .maxIters(MAX_ITERATIONS)
                .generateOptions(GenerateOptions.builder()
                        // 开启缓存，框架会自动在每次请求时对 system messages 和 最后一条消息 加上 cache_control （https://bailian.console.aliyun.com/cn-beijing?tab=doc#/doc/?type=model&url=2862577）
                        .cacheControl(true)
                        .build());

        ReActAgent agent = agentBuilder.build();
        return HarnessAgent.Builder.fromAgent(agent)
                .compaction(compactionConfig)
                .subagentFactory("itinerary_manage_agent", "收集差旅申请信息、提交审批、查询状态、修改或取消申请",
                        id -> (HarnessAgent) context.getBean("itineraryManageAgent", runtimeContext))
                .subagentFactory("itinerary_plan_agent", "审批通过后规划行程，搜索和比较交通、酒店方案",
                        id -> (HarnessAgent) context.getBean("itineraryPlanAgent", runtimeContext))
                .subagentFactory("info_agent", "查询差旅政策、目的地景点、签证及通用公共信息",
                        id -> (HarnessAgent) context.getBean("infoAgent", runtimeContext))
                .subagentFactory("booking_agent", "执行已确认方案的机票、酒店、火车票预订，或取消已有预订",
                        id -> (HarnessAgent) context.getBean("bookingAgent", runtimeContext))
                .build();
    }
}
