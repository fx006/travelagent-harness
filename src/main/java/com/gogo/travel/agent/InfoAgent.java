package com.gogo.travel.agent;

import com.gogo.travel.agent.common.PromptLoader;
import com.gogo.travel.agent.knowledge.KnowledgeSearchTools;
import com.gogo.travel.agent.tools.AgentHandoffTools;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.core.tool.Toolkit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;

import java.util.List;

import static com.gogo.travel.agent.middleware.ToolCircuitBreakerMiddleware.TOOL_CIRCUIT_BREAKER_GROUP;

/**
 * @author Hollis
 */
@Configuration("infoAgentConfiguration")
public class InfoAgent extends BaseSubAgent {

    /** 信息查询 Agent 最大推理迭代次数 */
    private static final int MAX_ITERATIONS = 5;

    @Autowired
    protected KnowledgeSearchTools knowledgeSearchTools;

    @Autowired
    protected AgentHandoffTools agentHandoffTools;

    @Bean(name = "infoAgent")
    @Scope("prototype")
    public HarnessAgent build(RuntimeContext runtimeContext) {
        Toolkit toolkit = new Toolkit();

        toolkit.createToolGroup(TOOL_CIRCUIT_BREAKER_GROUP, TOOL_CIRCUIT_BREAKER_GROUP, true);

        toolkit.registration().tool(policyTools).apply();
        toolkit.registration().tool(knowledgeSearchTools).apply();
        toolkit.registration().tool(agentHandoffTools).apply();
        toolkit.registration().tool(destinationLiveTools).group(TOOL_CIRCUIT_BREAKER_GROUP).apply();
        toolkit.registration().mcpClient(weatherMcpClient).enableTools(weatherMcpEnabledTools).apply();
        toolkit.registration().mcpClient(oriznVisaMcpClient).enableTools(oriznMcpEnabledTools).apply();

        ReActAgent agent = ReActAgent.builder()
                .name("InfoAgent")
                .description("信息查询助手，负责查询差旅政策标准、目的地旅游景点、签证入境政策及通用公共信息")
                .model(stableModel)
                .toolkit(toolkit)
                .permissionContext(commonPermissionContext())
                // 返回的 HarnessAgent 默认安装 CompactionMiddleware 与 ToolResultEvictionMiddleware。
                .enablePendingToolRecovery(true)
                .middlewares(List.of(dynamicTimeInjectionMiddleware, cliResultCompressMiddleware,
                        toolCircuitBreakerMiddleware, executionLoggerMiddleware, progressNotifierMiddleware,
                        activeAgentPersistenceMiddleware,
                        agentExecutionRegistryMiddleware))
                .stateStore(agentStateStoreFor("InfoAgent"))
                .sysPrompt(PromptLoader.loadStatic("info-agent-system.md"))
                .maxIters(MAX_ITERATIONS)
                .toolExecutionConfig(getToolConfig())
                .generateOptions(getGenerateOptions())
                .build();

        return HarnessAgent.Builder.fromAgent(agent)
                .compaction(compactionConfig)
                .build();
    }
}
