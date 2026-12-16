package com.gogo.travel.agent.context;

import com.gogo.travel.business.order.entity.TravelOrder;
import io.agentscope.core.agent.RuntimeContext;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Mutable, request-scoped tool caches carried inside {@link RuntimeContext}. */
public class AgentRuntimeContextData {

    private final Map<String, String> travelPolicyByCity = new ConcurrentHashMap<>();
    private volatile String userContactInfo;
    private volatile String userBaseLocation;
    private volatile String travelOrderId;
    private volatile TravelOrder cachedOrder;
    private volatile AgentHandoffRequest agentHandoffRequest;

    public static AgentRuntimeContextData from(RuntimeContext context) {
        AgentRuntimeContextData data = context != null ? context.get(AgentRuntimeContextData.class) : null;
        if (data == null) {
            throw new IllegalStateException("AgentRuntimeContextData is missing from RuntimeContext");
        }
        return data;
    }

    public String getTravelPolicy(String city) {
        return city != null ? travelPolicyByCity.get(city.trim()) : null;
    }

    public void setTravelPolicy(String city, String travelPolicy) {
        if (city != null && travelPolicy != null) {
            travelPolicyByCity.put(city.trim(), travelPolicy);
        }
    }

    public String getUserContactInfo() {
        return userContactInfo;
    }

    public void setUserContactInfo(String userContactInfo) {
        this.userContactInfo = userContactInfo;
    }

    public void invalidateUserContactInfo() {
        userContactInfo = null;
    }

    public String getUserBaseLocation() {
        return userBaseLocation;
    }

    public void setUserBaseLocation(String userBaseLocation) {
        this.userBaseLocation = userBaseLocation;
    }

    public void invalidateUserBaseLocation() {
        userBaseLocation = null;
    }

    public String getTravelOrderId() {
        return travelOrderId;
    }

    public void setTravelOrderId(String travelOrderId) {
        this.travelOrderId = travelOrderId;
    }

    public TravelOrder getCachedOrder() {
        return cachedOrder;
    }

    public void setCachedOrder(TravelOrder cachedOrder) {
        this.cachedOrder = cachedOrder;
        this.travelOrderId = cachedOrder != null ? cachedOrder.getOrderId() : null;
    }

    public AgentHandoffRequest getAgentHandoffRequest() {
        return agentHandoffRequest;
    }

    public void setAgentHandoffRequest(AgentHandoffRequest agentHandoffRequest) {
        this.agentHandoffRequest = agentHandoffRequest;
    }

    public void clearAgentHandoffRequest() {
        this.agentHandoffRequest = null;
    }
}
