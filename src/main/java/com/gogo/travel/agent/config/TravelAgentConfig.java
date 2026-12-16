package com.gogo.travel.agent.config;

import com.gogo.travel.agent.circuitbreaker.*;
import com.gogo.travel.agent.middleware.*;
import com.gogo.travel.agent.memory.TravelPreferenceLongTermMemoryFactory;
import com.gogo.travel.agent.registry.SseEmitterRegistry;
import com.gogo.travel.agent.session.ActiveAgentSessionStore;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.state.JdbcAgentStateStore;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.ClasspathSkillRepository;
import io.agentscope.core.skill.repository.FileSystemSkillRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.io.IOException;
import java.nio.file.Path;
import javax.sql.DataSource;

/**
 * @author Hollis
 */
@Configuration
@EnableAsync
@EnableScheduling
public class TravelAgentConfig {

    @Bean
    public CompactionConfig compactionConfig(@Qualifier("stableModel") Model stableModel) {
        return CompactionConfig.builder().model(stableModel).build();
    }

    @Bean
    public AgentSkillRepository fileSystemSkillRepository(
            @Value("${travel.skill.path:classpath:skills}") String skillPath) throws IOException {
        if (skillPath.startsWith("classpath:")) {
            return new ClasspathSkillRepository(skillPath.substring("classpath:".length()));
        }
        return new FileSystemSkillRepository(Path.of(skillPath));
    }

    /**
     * 旅行偏好长期记忆工厂。
     *
     * <p>基于百炼（Bailian）记忆库，按用户维度动态创建长期记忆实例，
     * 供 MasterAgent / ItineraryPlanAgent 在 {@code AGENT_CONTROL} 模式下使用。</p>
     */
    @Bean
    public TravelPreferenceLongTermMemoryFactory travelPreferenceLongTermMemoryFactory(
            @Value("${agentscope.dashscope.api-key:}") String apiKey,
            @Value("${agentscope.bailian.memory-library-id:}") String memoryLibraryId,
            @Value("${agentscope.bailian.project-id:}") String projectId,
            @Value("${agentscope.bailian.profile-schema:}") String profileSchema,
            com.gogo.travel.agent.memory.TravelPreferenceMemoryCache travelPreferenceMemoryCache) {
        return new TravelPreferenceLongTermMemoryFactory(apiKey, memoryLibraryId, projectId, profileSchema,
                travelPreferenceMemoryCache);
    }

    @Bean
    public AgentExecutionLoggerMiddleware agentExecutionLoggerMiddleware() {
        return new AgentExecutionLoggerMiddleware();
    }

    @Bean
    public ProgressNotifierMiddleware progressNotifierMiddleware(SseEmitterRegistry emitterRegistry) {
        return new ProgressNotifierMiddleware(emitterRegistry);
    }

    /**
     * AgentScope 2 的 MySQL 状态存储。
     */
    @Bean
    public AgentStateStore agentStateStore(DataSource dataSource) {
        var dialect = AbstractJdbcDialect.from(dataSource)
                .sessionStateTableName("agentscope_session")
                .autoCreateTable(false)
                .build();
        return new JdbcAgentStateStore(dataSource, dialect, false);
    }

    /**
     * Redis 消息监听容器，用于跨节点广播 Agent 中断消息。
     */
    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(RedisConnectionFactory connectionFactory) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        return container;
    }

    @Bean
    public ActiveAgentPersistenceMiddleware activeAgentPersistenceMiddleware(ActiveAgentSessionStore activeAgentSessionStore) {
        return new ActiveAgentPersistenceMiddleware(activeAgentSessionStore);
    }

    /**
     * 标题生成智能体专用线程池，避免异步标题生成阻塞主对话流程。
     */
    @Bean(name = "titleTaskExecutor")
    public ThreadPoolTaskExecutor titleTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("title-agent-");
        executor.initialize();
        return executor;
    }

    /**
     * Tool 维度熔断状态存储。
     *
     * <p>key 命名格式：{@code {prefix}fail:{toolName}} / {@code {prefix}gen:{toolName}}。
     * 用于 {@link ToolCircuitBreakerMiddleware} 的白名单 tool 熔断监控。</p>
     */
    @Bean("toolFailureStore")
    public CircuitBreakStore toolFailureStore(StringRedisTemplate redisTemplate,
                                              CircuitBreakerProperties properties) {
        return new CircuitBreakStore(redisTemplate, properties);
    }

    /**
     * Tool 维度熔断 Middleware。
     *
     * <p>通过 {@link ToolGroup#removeTool(String)} 将 tool 从所在 group 真正卸载，
     * 模型看不到即不会被调用；通过 {@link ToolGroup#addTool(String)} 恢复。</p>
     *
     * <p>所有 tool 维度熔断配置（开关 / 白黑名单 / 阈值 / 冷却 / Redis 键空间等）均走 {@link CircuitBreakerProperties}。</p>
     */
    @Bean
    public ToolCircuitBreakerMiddleware toolCircuitBreakerMiddleware(
            CircuitBreakerProperties properties,
            @Qualifier("toolFailureStore") CircuitBreakStore toolFailureStore) {
        return new ToolCircuitBreakerMiddleware(properties, toolFailureStore);
    }
}
