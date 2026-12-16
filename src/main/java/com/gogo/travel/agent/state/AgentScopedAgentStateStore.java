package com.gogo.travel.agent.state;

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Delegates to the shared store while assigning one session namespace per Agent. */
public final class AgentScopedAgentStateStore implements AgentStateStore {

    private final AgentStateStore delegate;
    private final String sessionPrefix;

    public AgentScopedAgentStateStore(AgentStateStore delegate, String agentName) {
        if (delegate == null) {
            throw new IllegalArgumentException("delegate must not be null");
        }
        if (agentName == null || agentName.isBlank()) {
            throw new IllegalArgumentException("agentName must not be blank");
        }
        this.delegate = delegate;
        this.sessionPrefix = "agent:" + agentName + ":";
    }

    private String scopedSessionId(String sessionId) {
        return sessionPrefix + sessionId;
    }

    @Override
    public void save(String userId, String sessionId, String key, State value) {
        delegate.save(userId, scopedSessionId(sessionId), key, value);
    }

    @Override
    public void save(String userId, String sessionId, String key, List<? extends State> values) {
        delegate.save(userId, scopedSessionId(sessionId), key, values);
    }

    @Override
    public boolean supportsVersioning() {
        return delegate.supportsVersioning();
    }

    @Override
    public <T extends State> VersionedState<T> getVersioned(
            String userId, String sessionId, String key, Class<T> type) {
        return delegate.getVersioned(userId, scopedSessionId(sessionId), key, type);
    }

    @Override
    public long saveIfVersion(String userId, String sessionId, String key, State value, long expectedVersion) {
        return delegate.saveIfVersion(userId, scopedSessionId(sessionId), key, value, expectedVersion);
    }

    @Override
    public <T extends State> Optional<T> get(String userId, String sessionId, String key, Class<T> type) {
        return delegate.get(userId, scopedSessionId(sessionId), key, type);
    }

    @Override
    public <T extends State> List<T> getList(String userId, String sessionId, String key, Class<T> type) {
        return delegate.getList(userId, scopedSessionId(sessionId), key, type);
    }

    @Override
    public boolean exists(String userId, String sessionId) {
        return delegate.exists(userId, scopedSessionId(sessionId));
    }

    @Override
    public void delete(String userId, String sessionId) {
        delegate.delete(userId, scopedSessionId(sessionId));
    }

    @Override
    public void delete(String userId, String sessionId, String key) {
        delegate.delete(userId, scopedSessionId(sessionId), key);
    }

    @Override
    public Set<String> listSessionIds(String userId) {
        return delegate.listSessionIds(userId).stream()
                .filter(sessionId -> sessionId.startsWith(sessionPrefix))
                .map(sessionId -> sessionId.substring(sessionPrefix.length()))
                .collect(Collectors.toSet());
    }
}
