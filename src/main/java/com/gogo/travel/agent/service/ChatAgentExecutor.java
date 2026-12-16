package com.gogo.travel.agent.service;

import io.agentscope.core.agent.RuntimeContext;
import com.alibaba.fastjson2.JSON;
import com.gogo.travel.agent.registry.AgentRegistry;
import com.gogo.travel.agent.MasterAgent;
import com.gogo.travel.agent.MiddlewareAgentBase;
import com.gogo.travel.agent.context.AgentHandoffRequest;
import com.gogo.travel.agent.context.AgentRuntimeContextData;
import com.gogo.travel.agent.context.AgentRuntimeContextFactory;
import com.gogo.travel.agent.registry.AgentExecutionRegistry;
import com.gogo.travel.agent.registry.SseEmitterRegistry;
import com.gogo.travel.agent.session.AgentInterruptBroadcast;
import com.gogo.travel.agent.session.AgentExecutionSummaryStore;
import com.gogo.travel.agent.session.AgentSession;
import com.gogo.travel.agent.session.AgentSessionManager;
import com.gogo.travel.agent.session.ActiveAgentSessionStore;
import com.gogo.travel.agent.session.MultiIntentPlanSessionStore;
import com.gogo.travel.agent.session.PendingToolSessionStore;
import com.gogo.travel.agent.session.record.ActiveAgentState;
import com.gogo.travel.agent.session.record.AgentExecutionSummary;
import com.gogo.travel.agent.session.record.PendingToolState;
import com.gogo.travel.agent.tools.UserInteractionTools;
import com.gogo.travel.business.chat.service.ChatHistoryService;
import com.gogo.travel.config.sensitive.SensitiveMasker;
import io.agentscope.core.agent.Agent;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.core.message.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.gogo.travel.agent.service.AgentPipelineService.PIPELINE_AGENT_NAMES;

/**
 * 聊天 Agent 执行器。
 *
 * <p>封装 Agent 的响应式订阅生命周期管理，包括：
 * <ul>
 *   <li>执行流水线、活跃子 Agent 快速续跑或 MasterAgent 续跑</li>
 *   <li>处理 Agent 执行结果（正常回复 / TOOL_SUSPENDED / 错误）</li>
 *   <li>中断正在执行的 Agent（本地中断 + 集群广播）</li>
 *   <li>恢复 ask_user 暂停的 Agent 执行（本地命中 / 跨节点重建）</li>
 *   <li>推荐问题生成与推送</li>
 * </ul>
 *
 * <p>从 {@code ChatController} 中提取此类的目的是实现 Controller 瘦身：
 * Controller 仅负责 HTTP 协议解析与参数校验，执行编排逻辑集中在此。</p>
 *
 * @author Hollis
 */
@Service
public class ChatAgentExecutor {

    private static final Logger logger = LoggerFactory.getLogger(ChatAgentExecutor.class);

    /** SSE 连接超时时间（毫秒），30 分钟，覆盖最长规划任务 */
    private static final long SSE_EMITTER_TIMEOUT_MILLIS = 1_800_000L;

    @Autowired
    private AgentRegistry agentRegistry;
    @Autowired
    private MasterAgent masterAgentConfiguration;
    @Autowired
    private AgentPipelineService agentPipelineService;
    @Autowired
    private SseEmitterRegistry emitterRegistry;
    @Autowired
    private AgentSessionManager agentSessionManager;
    @Autowired
    private AgentExecutionRegistry executionRegistry;
    @Autowired
    private AgentInterruptBroadcast interruptBroadcast;
    @Autowired
    private QuestionRecommendationService questionRecommendationService;
    @Autowired
    private PendingToolSessionStore pendingToolSessionStore;
    @Autowired
    private AgentExecutionSummaryStore agentExecutionSummaryStore;
    @Autowired
    private ActiveAgentSessionStore activeAgentSessionStore;
    @Autowired
    private MultiIntentPlanSessionStore multiIntentPlanSessionStore;
    @Autowired
    private ChatHistoryService chatHistoryService;
    @Autowired
    private ChatSseNotifier sseNotifier;

    /**
     * 创建新的 SseEmitter 实例（统一超时配置）。
     */
    public SseEmitter createEmitter() {
        return new SseEmitter(SSE_EMITTER_TIMEOUT_MILLIS);
    }

    /**
     * 处理简短继续信号：未完成的多意图任务续跑 MasterAgent；否则恢复活跃 Agent 的原 session。
     *
     * @return 已交给 Agent 执行为 true；没有可恢复状态时返回 false，由 Controller 走完整路由。
     */
    public boolean executeContinuation(String userId, String sessionId, List<Msg> inputMessages,
                                       String message, SseEmitter emitter, RuntimeContext runtimeContext) {
        // 多意图情况下，存在未完成的多意图计划，则交由 MasterAgent 续跑
        if (multiIntentPlanSessionStore.hasOngoingPlan(userId, sessionId)) {
            Agent masterAgent = agentRegistry.getAgent("MasterAgent", HarnessAgent.class, runtimeContext);
            if (masterAgent != null) {
                logger.info("[CHAT] 会话 {} 存在未结束的多意图计划，继续信号交由 MasterAgent 续跑", sessionId);
                executeAgent(masterAgent, inputMessages, message, emitter, runtimeContext);
                return true;
            }
        }

        ActiveAgentState activeAgent = activeAgentSessionStore.getActiveAgentState(sessionId);
        if (activeAgent == null) {
            return false;
        }

        String agentSessionId = activeAgent.agentSessionId();
        if ("MasterAgent".equals(activeAgent.agentName()) || agentSessionId == null || agentSessionId.isBlank()) {
            logger.info("[CHAT] 会话 {} 没有可续跑的子 Agent session，继续信号交由默认路由", sessionId);
            return false;
        }

        // agent_spawn 为子 Agent 分配独立 session；续跑时恢复此前保存的 session ID。
        RuntimeContext agentRuntimeContext = RuntimeContext.builder(runtimeContext)
                .sessionId(agentSessionId)
                .build();
        Agent targetAgent = agentRegistry.getAgent(activeAgent.agentName(), HarnessAgent.class, agentRuntimeContext);
        if (targetAgent == null) {
            return false;
        }
        logger.info("[CHAT] 会话 {} 继续信号续跑 Agent={}, agentSessionId={}",
                sessionId, activeAgent.agentName(), agentRuntimeContext.getSessionId());
        executeAgent(targetAgent, inputMessages, message, emitter, agentRuntimeContext);
        return true;
    }

    /**
     * 中断指定 session 正在执行的 Agent。
     *
     * <p>优先本地中断，本地未命中时通过 Redis Pub/Sub 广播到其他节点。
     * 同时清理 pending tool 状态与本地 Agent 缓存。</p>
     *
     * @return true 表示中断指令已发出
     */
    public boolean interrupt(String sessionId) {
        boolean interrupted = interruptBroadcast.interruptLocalSession(sessionId);
        if (!interrupted) {
            interruptBroadcast.broadcastInterrupt(sessionId);
            interrupted = true;
        }
        return interrupted;
    }

    /**
     * 新请求到达前的预中断：优雅停止本节点可能残留的同一 session 执行流，
     * 并通过 Redis Pub/Sub 广播到其他节点。
     */
    public void interruptPrevious(String sessionId) {
        executionRegistry.interruptLocal(sessionId);
        interruptBroadcast.broadcastInterrupt(sessionId);
    }

    /**
     * 执行 Agent 并将结果通过 SSE 流推送给前端。
     *
     * @param agent         目标 Agent（null 表示走完整 Pipeline 由 MasterAgent 协调），
     *                      可以是 {@link ReActAgent}，也可以是意图识别 / 问题改写这类流水线 Agent
     * @param inputMessages 用户输入消息列表
     * @param latestUserText 用户最新输入文本（用于推荐问题生成）
     * @param emitter       SSE 发射器
     * @param runtimeContext    本次执行的会话上下文（与 Agent 工具持有的同一实例）
     */
    public void executeAgent(Agent agent, List<Msg> inputMessages, String latestUserText,
                             SseEmitter emitter, RuntimeContext runtimeContext) {
        String sessionId = AgentRuntimeContextFactory.chatSessionId(runtimeContext);
        String userId = runtimeContext.getUserId();
        emitterRegistry.register(sessionId, emitter);
        long start = System.currentTimeMillis();
        AtomicBoolean suspended = new AtomicBoolean(false);
        AtomicReference<Msg> lastResult = new AtomicReference<>();
        AtomicReference<String> lastMaskedText = new AtomicReference<>();
        AtomicReference<Agent> resultAgent = new AtomicReference<>(agent);

        Mono<Msg> execution;
        if (agent == null) {
            execution = agentPipelineService.executeFullPipeline(inputMessages, runtimeContext);
        } else {
            logger.info("[EXECUTOR] 会话 {} 续跑入口执行 Agent: {}", sessionId, agent.getName());
            if (PIPELINE_AGENT_NAMES.contains(agent.getName())) {
                execution = agentPipelineService.executePipeline(inputMessages, runtimeContext, agent.getName());
            } else {
                execution = callAgent(agent, inputMessages, runtimeContext)
                        .flatMap(result -> dispatchHandoffOrRecordSummary(
                                agent, latestUserText, result, runtimeContext, resultAgent));
            }
        }

        execution.subscribe(
                        result -> {
                            long cost = System.currentTimeMillis() - start;
                            GenerateReason reason = result.getGenerateReason();
                            logger.info("[EXECUTOR] Agent 执行完成, 耗时{}ms, reason={}, 返回长度={}",
                                    cost, reason, result.getTextContent().length());
                            lastResult.set(result);
                            suspended.set(handleAgentResult(resultAgent.get(), result, emitter, sessionId, userId,
                                    runtimeContext, lastMaskedText));
                        },
                        error -> {
                            long cost = System.currentTimeMillis() - start;
                            logger.error("[EXECUTOR] Agent 执行失败, 耗时{}ms: {}",
                                    cost, error.getMessage(), error);
                            sseNotifier.sendError(emitter, error.getMessage());
                        },
                        () -> {
                            logger.info("[EXECUTOR] SSE 流主流程完成 sessionId={}", sessionId);
                            if (!suspended.get() && lastResult.get() != null) {
                                sendSuggestionsThenComplete(latestUserText, lastResult.get(),
                                        lastMaskedText.get(), emitter, sessionId);
                            } else {
                                emitter.complete();
                            }
                        });
    }

    private Mono<Msg> dispatchHandoffOrRecordSummary(Agent sourceAgent, String userMessage, Msg result,
                                                     RuntimeContext runtimeContext,
                                                     AtomicReference<Agent> resultAgent) {
        if (sourceAgent == null || "MasterAgent".equals(sourceAgent.getName())) {
            return Mono.just(result);
        }

        AgentHandoffRequest handoff = AgentHandoffRequest.from(runtimeContext);
        if (handoff != null) {
            String chatSessionId = AgentRuntimeContextFactory.chatSessionId(runtimeContext);
            AgentRuntimeContextData contextData = runtimeContext.get(AgentRuntimeContextData.class);
            if (contextData != null) {
                contextData.clearAgentHandoffRequest();
            }
            logger.info("[EXECUTOR] Agent {} 请求转交给 {}，交由 MasterAgent 调度 sessionId={}",
                    sourceAgent.getName(), handoff.targetAgent(), chatSessionId);

            Msg internalHandoff = Msg.builder()
                    .role(MsgRole.USER)
                    .name("user")
                    .content(TextBlock.builder()
                            .text("内部 Agent 交接请求（不是新的用户消息，也不需要再次询问用户已确认的操作）：\n"
                                    + handoff.toProtocolJson())
                            .build())
                    .build();
            RuntimeContext masterRuntimeContext = RuntimeContext.builder(runtimeContext)
                    .sessionId(chatSessionId)
                    .build();
            HarnessAgent masterAgent = masterAgentConfiguration.buildFromSessionState(masterRuntimeContext);
            if (masterAgent == null) {
                return Mono.error(new IllegalStateException("无法恢复主协调智能体以处理 Agent 交接"));
            }
            resultAgent.set(masterAgent);
            return masterAgent.call(List.of(internalHandoff), masterRuntimeContext);
        }

        recordSubAgentSummary(sourceAgent, userMessage, result, runtimeContext);
        return Mono.just(result);
    }

    private void recordSubAgentSummary(Agent agent, String userMessage, Msg result, RuntimeContext runtimeContext) {
        if (agent == null || result == null || runtimeContext == null || !isSubAgent(agent.getName())
                || result.getGenerateReason() == GenerateReason.INTERRUPTED) {
            return;
        }
        String chatSessionId = AgentRuntimeContextFactory.chatSessionId(runtimeContext);
        String resultText = result.getTextContent() != null ? result.getTextContent().trim() : "";
        if (resultText.length() > 5000) {
            resultText = resultText.substring(0, 5000) + "…（摘要已截断）";
        }
        agentExecutionSummaryStore.append(runtimeContext.getUserId(), chatSessionId,
                new AgentExecutionSummary(agent.getName(), normalize(userMessage), resultText,
                        result.getGenerateReason() != null ? result.getGenerateReason().name() : "UNKNOWN",
                        System.currentTimeMillis()));
    }

    private boolean isSubAgent(String agentName) {
        return "ItineraryPlanAgent".equals(agentName)
                || "ItineraryManageAgent".equals(agentName)
                || "BookingAgent".equals(agentName)
                || "InfoAgent".equals(agentName);
    }

    private String normalize(String value) {
        return value != null ? value.trim() : "";
    }

    /**
     * 恢复 ask_user 暂停的 Agent 执行（用户回复 Tool Suspend）。
     *
     * <p>集群支持：优先从本节点 {@link AgentSessionManager} 取已有实例；
     * 若本地未命中，则从共享 {@link PendingToolSessionStore} 读取 agentName 并重建实例。</p>
     *
     * @param runtimeContext  本次执行的会话上下文（与 Agent 工具持有的同一实例）
     * @param toolUseId   对应 ToolUseBlock 的 id
     * @param response    用户回复内容
     * @return SSE 发射器
     */
    public SseEmitter resume(RuntimeContext runtimeContext, String toolUseId, Object response) {
        String sessionId = runtimeContext.getSessionId();
        String userId = runtimeContext.getUserId();

        // --- 第零步：安全预中断 ---
        // 防止因前端竞态导致同一 session 仍有 Agent 在运行，避免并发执行。
        // 仅做本地中断，不广播：广播会清理 pendingToolSessionStore，而 resume 依赖它来恢复状态。
        executionRegistry.interruptLocal(sessionId);

        // --- 第一步：解析 Agent 实例 ---
        AgentSession localSession = agentSessionManager.getBySessionId(sessionId);
        HarnessAgent agent;
        boolean recoveredFromSession;
        String recoveredAgentSessionId = runtimeContext.getSessionId();

        if (localSession != null && localSession.getAgent() != null
                && toolUseId.equals(localSession.getPendingToolUseId())) {
            agent = localSession.getAgent();
            recoveredFromSession = false;
            logger.debug("[EXECUTOR] respond 命中本地 AgentSession, sessionId={}, toolUseId={}", sessionId, toolUseId);
        } else {
            if (localSession != null && localSession.getAgent() != null) {
                logger.info("[EXECUTOR] 本地 AgentSession 已过期(pendingToolUseId 不匹配: local={}, request={}), "
                        + "将从共享存储恢复, sessionId={}", localSession.getPendingToolUseId(), toolUseId, sessionId);
                agentSessionManager.remove(sessionId);
            }
            PendingToolState pending = pendingToolSessionStore.get(sessionId);
            if (pending == null) {
                SseEmitter emitter = new SseEmitter(0L);
                sseNotifier.sendError(emitter, "会话已过期或不存在，请重新开始对话");
                return emitter;
            }
            recoveredAgentSessionId = pending.agentSessionId() != null
                    ? pending.agentSessionId()
                    : runtimeContext.getSessionId();
            RuntimeContext recoveredRuntimeContext = withAgentSessionId(runtimeContext, recoveredAgentSessionId);
            agent = "MasterAgent".equals(pending.agentName())
                    ? masterAgentConfiguration.buildFromSessionState(recoveredRuntimeContext)
                    : agentRegistry.getAgent(pending.agentName(), HarnessAgent.class, recoveredRuntimeContext);
            if (agent == null) {
                SseEmitter emitter = new SseEmitter(0L);
                sseNotifier.sendError(emitter, "无法恢复会话：未知的 Agent 类型 " + pending.agentName());
                return emitter;
            }
            recoveredFromSession = true;
            logger.info("[EXECUTOR] respond 跨节点恢复, sessionId={}, agent={}, toolUseId={}",
                    sessionId, pending.agentName(), pending.toolUseId());
        }
        RuntimeContext callContext = !recoveredFromSession && localSession.getRuntimeContext() != null
                ? localSession.getRuntimeContext()
                : withAgentSessionId(runtimeContext, recoveredAgentSessionId);

        // --- 第二步：持久化用户回复 ---
        try {
            String userResponseText = response == null ? "" : (response instanceof String s ? s : JSON.toJSONString(response));
            chatHistoryService.saveUserMessage(sessionId, userId, userResponseText);
        } catch (Exception e) {
            logger.warn("[EXECUTOR] 保存用户回复失败 sessionId={}: {}", sessionId, e.getMessage());
        }

        // --- 第三步：构建 ToolResultBlock ---
        String responseText;
        if (response == null) {
            responseText = "";
        } else if (response instanceof String s) {
            responseText = s;
        } else {
            responseText = JSON.toJSONString(response);
        }
        ToolResultBlock resultBlock = new ToolResultBlock(
                toolUseId,
                UserInteractionTools.TOOL_NAME,
                List.of(TextBlock.builder().text(responseText).build()));
        Msg toolResultMsg = Msg.builder()
                .role(MsgRole.TOOL)
                .name("user")
                .content(resultBlock)
                .build();

        // --- 第四步：续跑 Agent ---
        SseEmitter emitter = new SseEmitter(SSE_EMITTER_TIMEOUT_MILLIS);
        emitterRegistry.register(sessionId, emitter);
        AtomicBoolean suspended = new AtomicBoolean(false);
        AtomicReference<Msg> lastResult = new AtomicReference<>();
        AtomicReference<String> lastMaskedText = new AtomicReference<>();
        final HarnessAgent finalAgent = agent;
        final String finalResponseText = responseText;

        callContext.put("resuming", !recoveredFromSession);
        agent.call(List.of(toolResultMsg), callContext)
                .subscribe(
                        result -> {
                            lastResult.set(result);
                            recordSubAgentSummary(finalAgent, "用户回复：" + finalResponseText,
                                    result, callContext);
                            suspended.set(handleAgentResult(finalAgent, result, emitter, sessionId, userId,
                                    callContext, lastMaskedText));
                        },
                        error -> {
                            logger.error("[EXECUTOR] 恢复 Agent 执行失败 sessionId={}: {}",
                                    sessionId, error.getMessage(), error);
                            agentSessionManager.remove(sessionId);
                            pendingToolSessionStore.clear(sessionId);
                            sseNotifier.sendError(emitter, error.getMessage());
                        },
                        () -> {
                            logger.info("[EXECUTOR] 恢复执行 SSE 流完成 sessionId={}", sessionId);
                            if (!suspended.get()) {
                                agentSessionManager.remove(sessionId);
                                pendingToolSessionStore.clear(sessionId);
                            }
                            if (!suspended.get() && isMasterAgent(finalAgent) && lastResult.get() != null) {
                                sendSuggestionsThenComplete(finalResponseText, lastResult.get(),
                                        lastMaskedText.get(), emitter, sessionId);
                            } else {
                                emitter.complete();
                            }
                        });
        return emitter;
    }

    // ===================== 内部方法 =====================

    public static Mono<Msg> callAgent(Agent agent, List<Msg> messages, RuntimeContext runtimeContext) {
        if (agent instanceof HarnessAgent harnessAgent) {
            return harnessAgent.call(messages, runtimeContext);
        }
        if (agent instanceof MiddlewareAgentBase analysisAgent) {
            return analysisAgent.call(messages, runtimeContext);
        }
        return agent.call(messages);
    }

    private static RuntimeContext withAgentSessionId(RuntimeContext runtimeContext, String agentSessionId) {
        if (runtimeContext == null || agentSessionId == null || agentSessionId.isBlank()
                || agentSessionId.equals(runtimeContext.getSessionId())) {
            return runtimeContext;
        }
        return RuntimeContext.builder(runtimeContext).sessionId(agentSessionId).build();
    }

    /**
     * 处理 Agent 执行结果：如果是 TOOL_SUSPENDED，则缓存 Agent 实例并向前端推送 user_interaction 事件；
     * 否则直接推送最终文本回复。
     *
     * @param maskedTextRef 输出参数：非 TOOL_SUSPENDED 时存放脱敏后的文本，供推荐问生成使用
     * @return true 表示当前结果触发了暂停，需要等待用户回复
     */
    private boolean handleAgentResult(Agent agent, Msg result, SseEmitter emitter,
                                      String sessionId, String userId, RuntimeContext runtimeContext,
                                      AtomicReference<String> maskedTextRef) {
        if (result.getGenerateReason() == GenerateReason.TOOL_SUSPENDED) {
            ToolUseBlock toolUse = sseNotifier.extractAskUserToolUse(result);
            if (toolUse != null) {
                String agentName = agent != null ? agent.getName() : "MasterAgent";
                logger.info("[EXECUTOR] Agent 执行结果触发工具调用暂停, sessionId={}, agent={}, toolUseId={}",
                        sessionId, agentName, toolUse.getId());
                // 本地缓存（同节点快速恢复）；仅 ReActAgent 支持工具暂停后的续跑
                HarnessAgent resumableAgent = agent instanceof HarnessAgent harnessAgent ? harnessAgent : null;
                agentSessionManager.register(new AgentSession(sessionId, resumableAgent, toolUse.getId(), runtimeContext));
                // 持久化到共享 Session（集群任意节点恢复）
                pendingToolSessionStore.save(sessionId, agentName, toolUse.getId(),
                        UserInteractionTools.TOOL_NAME, runtimeContext.getSessionId());
                sseNotifier.sendUserInteraction(emitter, toolUse, sessionId);
                return true;
            }
        }
        // 返回给前端的最终答案做敏感信息脱敏
        String text = SensitiveMasker.mask(result.getTextContent());
        maskedTextRef.set(text);
        String agentName = agent != null ? agent.getName() : "MasterAgent";
        String messageId = null;
        try {
            messageId = chatHistoryService.saveAssistantMessage(sessionId, userId, text, agentName, null);
        } catch (Exception e) {
            logger.warn("[EXECUTOR] 保存AI回复失败 sessionId={}: {}", sessionId, e.getMessage());
        }
        sseNotifier.sendMessage(emitter, text);
        // 先发正文再发 messageId，前端拿到后回填到刚渲染出的这条消息上
        sseNotifier.sendMessageId(emitter, messageId);
        return false;
    }

    /**
     * 在 Agent 返回最终答案后，调用问题推荐智能体生成推荐问题，
     * 通过 SSE 推送给前端，然后关闭流。
     */
    private void sendSuggestionsThenComplete(String latestUserText, Msg finalResult,
                                             String maskedAssistantText,
                                             SseEmitter emitter, String sessionId) {
        if (finalResult.getGenerateReason() == GenerateReason.TOOL_SUSPENDED
                || finalResult.getGenerateReason() == GenerateReason.INTERRUPTED) {
            emitter.complete();
            return;
        }
        questionRecommendationService.recommend(latestUserText, maskedAssistantText)
                .subscribe(
                        suggestions -> {
                            if (!suggestions.isEmpty()) {
                                sseNotifier.sendSuggestions(emitter, suggestions, sessionId);
                            }
                        },
                        error -> logger.warn("[EXECUTOR] 推荐问题生成失败 sessionId={}: {}", sessionId, error.getMessage()),
                        emitter::complete);
    }

    private boolean isMasterAgent(Agent agent) {
        if (agent == null) {
            return true;
        }
        return "MasterAgent".equals(agent.getName());
    }
}
