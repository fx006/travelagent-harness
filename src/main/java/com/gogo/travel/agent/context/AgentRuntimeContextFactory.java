package com.gogo.travel.agent.context;

import io.agentscope.core.agent.RuntimeContext;

/** Creates one request-scoped AgentScope runtime context with the app's mutable tool data attached. */
public final class AgentRuntimeContextFactory {

    private static final String CHAT_SESSION_ID = "gogo.chatSessionId";

    private AgentRuntimeContextFactory() {
    }

    public static RuntimeContext create(String userId, String sessionId) {
        RuntimeContext context = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        if (sessionId != null) {
            context.put(CHAT_SESSION_ID, sessionId);
        }
        context.put(AgentRuntimeContextData.class, new AgentRuntimeContextData());
        return context;
    }

    /** Harness children have their own session ID but report to the originating chat. */
    public static String chatSessionId(RuntimeContext context) {
        if (context == null) {
            return null;
        }
        String chatId = context.get(CHAT_SESSION_ID);
        return chatId != null ? chatId : context.getSessionId();
    }
}
