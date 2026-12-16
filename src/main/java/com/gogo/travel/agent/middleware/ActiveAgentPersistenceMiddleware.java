package com.gogo.travel.agent.middleware;

import com.gogo.travel.agent.session.ActiveAgentSessionStore;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.util.Objects;
import java.util.function.Function;

import static com.gogo.travel.agent.context.AgentRuntimeContextFactory.chatSessionId;

/**
 * @author Hollis
 */
public class ActiveAgentPersistenceMiddleware implements MiddlewareBase {

    private static final Logger logger = LoggerFactory.getLogger(ActiveAgentPersistenceMiddleware.class);

    private final ActiveAgentSessionStore activeAgentSessionStore;

    public ActiveAgentPersistenceMiddleware(ActiveAgentSessionStore activeAgentSessionStore) {
        this.activeAgentSessionStore = activeAgentSessionStore;
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                   Function<AgentInput, Flux<AgentEvent>> next) {
        String sessionId = chatSessionId(ctx);
        String agentName = agent != null ? agent.getName() : null;
        if (sessionId == null) {
            logger.debug("[ActiveAgentPersistence] RuntimeContext 中没有 sessionId，跳过活跃 Agent 记录");
        } else if (!Objects.equals(agentName, "MasterAgent")) {
            activeAgentSessionStore.setActiveAgent(sessionId, agentName, ctx.getSessionId());
            logger.info("[ActiveAgentPersistence] session={} 活跃 Agent 已切换为 {}, agentSessionId={}",
                    sessionId, agentName, ctx.getSessionId());
        }
        return next.apply(input);
    }
}
