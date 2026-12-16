package com.gogo.travel.agent;

import com.gogo.travel.agent.memory.TravelPreferenceLongTermMemoryFactory;
import com.gogo.travel.agent.middleware.*;
import com.gogo.travel.agent.state.AgentScopedAgentStateStore;
import com.gogo.travel.agent.tools.*;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.memory.LongTermMemory;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.coding.ShellCommandTool;
import io.agentscope.core.tool.file.ReadFileTool;
import io.agentscope.core.tool.file.WriteFileTool;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * 子智能体抽象基类，集中沉淀所有子类复用的成员变量与工具方法。
 *
 * @author Hollis
 */

public abstract class BaseSubAgent {

    /**
     * 子 Agent 工具执行超时（分钟）
     */
    protected static final int TOOL_TIMEOUT_MINUTES = 1;
    /**
     * 子 Agent 工具最大尝试次数（含首次）
     */
    protected static final int TOOL_MAX_ATTEMPTS = 3;
    /**
     * 子 Agent 工具初始退避时间（秒）
     */
    protected static final int TOOL_INITIAL_BACKOFF_SECONDS = 3;

    @Autowired
    protected AgentExecutionLoggerMiddleware executionLoggerMiddleware;

    @Autowired
    protected AgentExecutionRegistryMiddleware agentExecutionRegistryMiddleware;

    @Autowired
    protected AgentStateStore agentStateStore;

    @Autowired
    protected ProgressNotifierMiddleware progressNotifierMiddleware;

    @Autowired
    protected ActiveAgentPersistenceMiddleware activeAgentPersistenceMiddleware;

    @Autowired
    protected TravelPreferenceLongTermMemoryFactory memoryFactory;

    @Autowired
    protected PolicyTools policyTools;

    @Autowired
    protected TravelOrderReadTools travelOrderReadTools;

    @Autowired
    protected BookingReadTools bookingReadTools;

    @Autowired
    protected AgentSkillRepository skillRepository;

    @Autowired
    protected UserInfoReadTools userInfoReadTools;

    @Autowired
    protected UserInfoWriteTools userInfoWriteTools;

    @Autowired
    protected DestinationLiveTools destinationLiveTools;

    /**
     * 第三方 API Key 统一管理工具（check_/save_flight_api_key、check_/save_tuniu_api_key）。
     */
    @Autowired
    protected ApiKeyTools apiKeyTools;

    @Autowired
    protected ItineraryPlannerTools itineraryPlannerTools;

    @Autowired
    protected ItineraryPlanReadTools itineraryPlanReadTools;

    @Autowired
    protected FlightApiKeyMiddleware flightApiKeyMiddleware;

    @Autowired
    protected RghUserIsolationMiddleware rghUserIsolationMiddleware;

    @Autowired
    protected TuniuApiKeyMiddleware tuniuApiKeyMiddleware;

    @Autowired
    protected SkillContentCollapseMiddleware skillContentCollapseMiddleware;

    @Autowired(required = false)
    @Qualifier("weatherMcpClient")
    @Nullable
    protected McpClientWrapper weatherMcpClient;

    @Autowired
    protected CompactionConfig compactionConfig;

    @Autowired
    @Qualifier("stableModel")
    protected Model stableModel;

    @Autowired
    @Qualifier("strongModel")
    protected Model strongModel;

    @Autowired
    @Qualifier("strongModelWithThinking")
    protected Model strongModelWithThinking;

    /**
     * 天气 MCP 工具白名单（从 {@code app.weather-mcp.enabled-tools} 读取）。
     * Spring 自动按逗号分隔解析为 {@code List<String>}。
     */
    @Value("${app.weather-mcp.enabled-tools:}")
    protected List<String> weatherMcpEnabledTools;

    @Autowired(required = false)
    @Qualifier("oriznVisaMcpClient")
    @Nullable
    protected McpClientWrapper oriznVisaMcpClient;

    /**
     * Orizn Visa MCP 工具白名单（从 {@code app.orizn-mcp.enabled-tools} 读取）。
     */
    @Value("${app.orizn-mcp.enabled-tools:}")
    protected List<String> oriznMcpEnabledTools;

    @Autowired
    protected ToolCircuitBreakerMiddleware toolCircuitBreakerMiddleware;

    /**
     * MCP/CLI 工具结果去重 Middleware。
     */
    @Autowired
    protected CliResultCompressMiddleware cliResultCompressMiddleware;

    /**
     * 动态时间注入 Middleware：在每轮 LLM 推理前向 inputMessages 中插入包含当前时间的 system 消息，
     * 保持主 system prompt 前缀稳定以利用百炼隐式缓存。
     */
    @Autowired
    protected DynamicTimeInjectionMiddleware dynamicTimeInjectionMiddleware;

    /**
     * 为当前请求用户构造长期记忆。
     *
     * @param factory 长期记忆工厂；为 {@code null} 时直接返回 {@code null}
     * @return 长期记忆实例；factory 为 {@code null} 时返回 {@code null}
     */
    protected static LongTermMemory createLongTermMemory(TravelPreferenceLongTermMemoryFactory factory,
                                                         RuntimeContext runtimeContext) {
        if (factory == null) {
            return null;
        }
        return factory.create(runtimeContext != null ? runtimeContext.getUserId() : null, 20);
    }

    /**
     * ReActAgent uses a fixed state key, so each agent needs its own session slot.
     */
    protected AgentStateStore agentStateStoreFor(String agentName) {
        return new AgentScopedAgentStateStore(agentStateStore, agentName);
    }

    /**
     * 子智能体权限上下文：BYPASS 模式，全量放行。
     * <p> DEFAULT 模式下所有未命中 ALLOW 规则的工具调用都会进入 ASKING 状态并暂停等待人工确认。
     */
    protected PermissionContextState commonPermissionContext() {
        return PermissionContextState.builder()
                .mode(PermissionMode.BYPASS)
                .build();
    }

    /**
     * 注册 AgentScope 2.0 SkillRepository 代码执行提示所依赖的 shell 与文件工具。
     */
    protected static void registerSkillCodeExecutionTools(
            Toolkit toolkit, Set<String> allowedCommands) {
        toolkit.registration().tool(new ShellCommandTool(null, allowedCommands, null)).apply();
        toolkit.registration().tool(new ReadFileTool()).apply();
        toolkit.registration().tool(new WriteFileTool()).apply();
    }

    /**
     * 子类默认的工具执行配置：最多等 1 分钟、最多 3 次尝试（含首次）、初始退避 3 秒、仅网络错误时重试。
     * 子类如需差异化配置可自行构建 {@link ExecutionConfig}。
     */
    public ExecutionConfig getToolConfig() {
        return ExecutionConfig.builder()
                .timeout(Duration.ofMinutes(TOOL_TIMEOUT_MINUTES))
                .maxAttempts(TOOL_MAX_ATTEMPTS)
                .initialBackoff(Duration.ofSeconds(TOOL_INITIAL_BACKOFF_SECONDS))
                .retryOn(error -> error instanceof java.io.IOException)
                .build();
    }

    public GenerateOptions getEnableThinkingGenerateOptions(Integer thinkingBudget) {
        return GenerateOptions.builder()
                // 开启缓存，框架会自动在每次请求时对 system messages 和 最后一条消息 加上 cache_control （https://bailian.console.aliyun.com/cn-beijing?tab=doc#/doc/?type=model&url=2862577）
//                .cacheControl(true)
                // 深度思考模型有时会生成冗长的推理过程，增加等待时间并消耗更多 Token。通过thinking_budget参数可设置推理过程的最大 Token 数，超过限制后模型立即输出回复。
                .thinkingBudget(thinkingBudget)
                .build();
    }

    public GenerateOptions getGenerateOptions() {
        return GenerateOptions.builder()
                // 开启缓存，框架会自动在每次请求时对 system messages 和 最后一条消息 加上 cache_control （https://bailian.console.aliyun.com/cn-beijing?tab=doc#/doc/?type=model&url=2862577）
//                .cacheControl(true)
                .build();
    }

}
