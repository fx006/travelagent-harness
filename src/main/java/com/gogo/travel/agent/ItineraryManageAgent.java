package com.gogo.travel.agent;

import com.gogo.travel.agent.common.PromptLoader;
import com.gogo.travel.agent.tools.AgentHandoffTools;
import com.gogo.travel.agent.tools.TravelOrderConflictTools;
import com.gogo.travel.agent.tools.TravelOrderWriteTools;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.core.tool.Toolkit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;

import java.util.List;

/**
 * @author Hollis
 */
@Configuration("itineraryManageAgentConfiguration")
public class ItineraryManageAgent extends BaseSubAgent {

    /**
     * 差旅单写工具集（submit_travel_approval / query_approval_status / cancel / modify）。
     */
    @Autowired
    protected TravelOrderWriteTools travelOrderWriteTools;

    /**
     * 行程冲突检测工具（check_travel_order_conflicts）。
     */
    @Autowired
    protected TravelOrderConflictTools travelOrderConflictTools;

    @Autowired
    protected AgentHandoffTools agentHandoffTools;

    /**
     * 行程管理 Agent 最大推理迭代次数
     */
    private static final int MAX_ITERATIONS = 10;

    @Bean(name = "itineraryManageAgent")
    @Scope("prototype")
    public HarnessAgent build(RuntimeContext runtimeContext) {

        Toolkit toolkit = new Toolkit();
        // submit/query_approval/cancel/modify
        toolkit.registration().tool(travelOrderWriteTools).apply();
        // query_travel_order
        toolkit.registration().tool(travelOrderReadTools).apply();
        // query_booking_record（查询外部预订记录：机票/酒店/火车票等）
        toolkit.registration().tool(bookingReadTools).apply();
        // check_travel_order_conflicts（行程冲突检测：时间重叠 + 跨城衍接）
        toolkit.registration().tool(travelOrderConflictTools).apply();
        toolkit.registration().tool(agentHandoffTools).apply();
        // 用户信息查询与维护
        toolkit.registration().tool(userInfoReadTools).apply();
        toolkit.registration().tool(userInfoWriteTools).apply();

        ReActAgent agent = ReActAgent.builder()
                .name("ItineraryManageAgent")
                .description("行程单全生命周期管理助手，负责收集信息、提交审批、查询差旅单/审批状态、取消出差申请、修改出差申请")
                .model(strongModel)
                .toolkit(toolkit)
                .permissionContext(commonPermissionContext())
                // 返回的 HarnessAgent 默认安装 CompactionMiddleware 与 ToolResultEvictionMiddleware。
                .enablePendingToolRecovery(true)
                .middlewares(List.of(dynamicTimeInjectionMiddleware, executionLoggerMiddleware,
                        progressNotifierMiddleware,
                        activeAgentPersistenceMiddleware, agentExecutionRegistryMiddleware))
                .stateStore(agentStateStoreFor("ItineraryManageAgent"))
                .sysPrompt(PromptLoader.loadStatic("itinerary-manage-agent-system.md"))
                .maxIters(MAX_ITERATIONS)
                .toolExecutionConfig(getToolConfig())
                .generateOptions(getGenerateOptions())
                .build();

        return HarnessAgent.Builder.fromAgent(agent)
                .compaction(compactionConfig)
                .build();
    }
}
