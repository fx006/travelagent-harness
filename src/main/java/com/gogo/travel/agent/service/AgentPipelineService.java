package com.gogo.travel.agent.service;

import io.agentscope.core.agent.RuntimeContext;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.gogo.travel.agent.IntentRecognitionAgent;
import com.gogo.travel.agent.MasterAgent;
import com.gogo.travel.agent.QueryRewritingAgent;
import com.gogo.travel.agent.context.MultiIntentPlan;
import com.gogo.travel.agent.intent.IntentRecognitionResult;
import com.gogo.travel.agent.intent.IntentRecognitionRouter;
import com.gogo.travel.agent.registry.AgentExecutionRegistry;
import com.gogo.travel.agent.registry.AgentRegistry;
import com.gogo.travel.agent.intent.MultiIntentPlanFactory;
import com.gogo.travel.agent.session.MultiIntentPlanSessionStore;
import com.gogo.travel.agent.tools.UserInteractionTools;
import com.gogo.travel.business.chat.entity.ChatMessage;
import com.gogo.travel.business.chat.service.ChatHistoryService;
import com.gogo.travel.business.chat.service.ConversationTitleService;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.core.message.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 编排差旅 Agent 调用流水线，把「问题改写」与「意图识别」集成为一条条件流水线：
 *
 * <ol>
 *   <li>先用<b>原始问题</b>做 L1/L2 快速意图识别（{@link IntentRecognitionRouter}，不触发 L3 LLM）；</li>
 *   <li>若 L1/L2 命中：无需问题改写，直接进入调度；</li>
 *   <li>若 L1/L2 未命中：执行问题改写（QueryRewritingAgent），再对改写结果重新走完整
 *       L1/L2/L3（IntentRecognitionAgent），随后进入调度；</li>
 *   <li>调度：统一交给 MasterAgent 路由。</li>
 * </ol>
 *
 * <p>把问题改写做成「仅在 L1/L2 未命中时才触发」的条件步骤，可以让高频、表达清晰的请求
 * 完全省去一次改写 LLM 调用，降低延迟与成本；只有真正存在指代歧义、需要上下文补全的请求
 * 才付出改写代价。</p>
 *
 * <p>曾经尝试过「单意图 + 高置信度直跳子智能体、跳过 MasterAgent」以省掉一次 LLM 推理，
 * 该方案已回滚（原因见
 * <a href="https://thoughts.aliyun.com/workspaces/6963289eb0fc2e001bb052eb/docs/6a74c140c71a89000194979b">设计记录</a>），
 * 相关代码已删除，调度统一走 MasterAgent。</p>
 *
 * @author Hollis
 */
@Service
public class AgentPipelineService {

    private static final Logger logger = LoggerFactory.getLogger(AgentPipelineService.class);

    private static final String MASTER_AGENT_NAME = "MasterAgent";

    private static final String INTENT_RECOGNITION_AGENT_NAME = "IntentRecognitionAgent";

    private static final String QUERY_REWRITING_AGENT_NAME = "QueryRewritingAgent";

    public static final Set<String> PIPELINE_AGENT_NAMES = Set.of(QUERY_REWRITING_AGENT_NAME, INTENT_RECOGNITION_AGENT_NAME, MASTER_AGENT_NAME);

    /**
     * 可直跳的子智能体
     */
    private static final Set<String> DISPATCHABLE_BEAN_NAMES = Set.of("infoAgent");

    /**
     * AgentScope 默认的英文中断恢复提示文本。
     */
    private static final String DEFAULT_INTERRUPT_RECOVERY_TEXT =
            "I noticed that you have interrupted me. What can I do for you?";

    /**
     * 被中断后返回给前端的中文提示文本。
     */
    private static final String CHINESE_INTERRUPT_RECOVERY_TEXT =
            "已停止生成。请告诉我接下来有什么可以帮您的？";

    /**
     * 问题改写智能体加载最近多少条 chat_message 作为上下文。
     */
    private static final int RECENT_MESSAGE_LIMIT = 10;

    @Autowired
    private AgentRegistry agentRegistry;

    @Autowired
    private MasterAgent masterAgentConfiguration;

    @Autowired
    private ConversationTitleService conversationTitleService;

    @Autowired
    private ChatHistoryService chatHistoryService;

    @Autowired
    private IntentRecognitionRouter intentRecognitionRouter;

    @Autowired
    private MultiIntentPlanFactory multiIntentPlanFactory;

    @Autowired
    private MultiIntentPlanSessionStore multiIntentPlanSessionStore;

    public Mono<Msg> executePipeline(List<Msg> inputMessages, RuntimeContext runtimeContext, String activeAgentName) {
        if (activeAgentName == null) {
            return executeFullPipeline(inputMessages, runtimeContext);
        }
        if (MASTER_AGENT_NAME.equals(activeAgentName)) {
            // 明确继续/确认信号：直接续跑 MasterAgent，不做意图重识别
            return executeMasterAgentDirectly(inputMessages, runtimeContext);
        } else if (INTENT_RECOGNITION_AGENT_NAME.equals(activeAgentName)) {
            // 对于 MasterAgent 等需要重新识别意图的 Agent，走从意图识别开始的流水线
            return executeFromIntentRecognition(inputMessages, runtimeContext);
        } else {
            // 其他情况：直接续跑完整流水线
            return executeFullPipeline(inputMessages, runtimeContext);
        }
    }

    /**
     * 执行完整流水线。
     *
     * @param inputMessages 用户原始消息列表
     * @param runtimeContext    本次执行的会话上下文
     * @return MasterAgent 的最终回复
     */
    public Mono<Msg> executeFullPipeline(List<Msg> inputMessages, RuntimeContext runtimeContext) {
        String sessionId = runtimeContext.getSessionId();
        String userId = runtimeContext.getUserId();
        String originalQuestion = extractLatestUserText(inputMessages);

        // 第一步：先用原始问题做 L1/L2 快速意图识别（不触发 L3 LLM）。
        return Mono.fromCallable(() -> intentRecognitionRouter.route(originalQuestion))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(fastHit -> {
                    if (fastHit.isPresent()) {
                        // L1/L2 命中：无需问题改写，直接进入后续调度。
                        String intentJson = JSON.toJSONString(fastHit.get().toJsonMap());
                        logger.info("[PIPELINE] L1/L2 命中，跳过问题改写，直接调度: {}", intentJson);
                        // 异步更新对话标题
                        conversationTitleService.updateTitleAsync(sessionId, userId, originalQuestion, intentJson);
                        return dispatchByIntent(intentJson, inputMessages, originalQuestion, runtimeContext);
                    }
                    // L1/L2 未命中：先做问题改写，再重新走 L1/L2/L3 及后续流程。
                    logger.info("[PIPELINE] L1/L2 未命中，进入问题改写后重新识别流程");
                    return rewriteThenRecognizeAndDispatch(inputMessages, runtimeContext);
                });
    }

    /**
     * L1/L2 未命中时的降级流程：问题改写（QueryRewritingAgent）→ 重新意图识别
     * （IntentRecognitionAgent，此时走完整 L1/L2/L3）→ 调度。
     */
    private Mono<Msg> rewriteThenRecognizeAndDispatch(List<Msg> inputMessages, RuntimeContext runtimeContext) {
        String sessionId = runtimeContext.getSessionId();
        String userId = runtimeContext.getUserId();
        QueryRewritingAgent queryRewritingAgent = agentRegistry.getAgent(QUERY_REWRITING_AGENT_NAME, QueryRewritingAgent.class);
        IntentRecognitionAgent intentRecognitionAgent = agentRegistry.getAgent(INTENT_RECOGNITION_AGENT_NAME, IntentRecognitionAgent.class);

        // 从 chat_message 表加载最近 N 条对话历史，
        // 拼接到本轮输入之前，使问题改写智能体获得跨 Agent 的全量上下文用于指代消除。
        List<Msg> rewriteInput = buildRewriteInput(inputMessages, sessionId);

        return queryRewritingAgent.call(rewriteInput, runtimeContext)
                .flatMap(rewriteResult -> {
                    if (isInterruptRecovery(rewriteResult)) {
                        logger.info("[PIPELINE] QueryRewritingAgent 被优雅中断，终止流水线并返回中文提示");
                        return Mono.just(buildInterruptRecoveryMsg());
                    }
                    String rewrittenQuestion = parseRewrittenQuestion(rewriteResult.getTextContent());
                    logger.info("[PIPELINE] 问题改写完成: {}", rewrittenQuestion);
                    return intentRecognitionAgent.call(buildIntentInput(rewrittenQuestion), runtimeContext)
                            .flatMap(intentResult -> {
                                if (isInterruptRecovery(intentResult)) {
                                    logger.info("[PIPELINE] IntentRecognitionAgent 被优雅中断，终止流水线并返回中文提示");
                                    return Mono.just(buildInterruptRecoveryMsg());
                                }
                                String intentJson = intentResult.getTextContent();
                                logger.info("[PIPELINE] 意图识别完成: {}", intentJson);
                                conversationTitleService.updateTitleAsync(sessionId, userId, rewrittenQuestion, intentJson);
                                return dispatchByIntent(intentJson, inputMessages, rewrittenQuestion, runtimeContext);
                            });
                });
    }

    /**
     * 根据意图识别结果进行调度
     *
     * @param intentJson      意图识别结果 JSON
     * @param inputMessages   用户原始消息列表
     * @param contextQuestion 供下游 Agent 使用的上下文问题（改写后的问题或原始问题）
     */
    private Mono<Msg> dispatchByIntent(String intentJson, List<Msg> inputMessages,
                                       String contextQuestion, RuntimeContext runtimeContext) {
        String sessionId = runtimeContext.getSessionId();
        MultiIntentPlan plan;
        try {
            plan = multiIntentPlanFactory.create(intentJson, contextQuestion);
        } catch (Exception e) {
            logger.error("[PIPELINE] 多意图工作流初始化失败，停止自动调度 sessionId={}", sessionId, e);
            return Mono.error(e);
        }
//        Optional<DirectDispatchPlan> planOpt = tryPlanDirectDispatch(intentJson);
//        if (planOpt.isPresent()) {
//            DirectDispatchPlan plan = planOpt.get();
//            logger.info("[PIPELINE] 单意图高置信直跳：{} (intent={}, confidence={})，跳过 MasterAgent",
//                    plan.beanName(), plan.intentCode(), plan.confidence());
//            return dispatchSubAgentDirectly(plan, inputMessages, contextQuestion, runtimeContext);
//        }

        RuntimeContext callContext = runtimeContext;
        if (plan != null) {
            // The seed belongs only to the first call. A resumed call uses the saved task state.
            callContext = RuntimeContext.builder(runtimeContext).build();
            callContext.put(MultiIntentPlan.class, plan);
        } else {
            // 单意图请求不创建任务列表，清除上一轮多意图计划。
            multiIntentPlanSessionStore.clearPlan(runtimeContext.getUserId(), sessionId);
        }
        HarnessAgent masterAgent = agentRegistry.getAgent(MASTER_AGENT_NAME, HarnessAgent.class, runtimeContext);

        return masterAgent.call(buildMasterInput(inputMessages, contextQuestion, intentJson), callContext)
                .flatMap(masterResult -> handleMasterResult(masterResult, sessionId));
    }

    /**
     * 统一处理 MasterAgent 的返回：中断恢复 / 等待用户输入 / 正常结果。
     */
    private Mono<Msg> handleMasterResult(Msg masterResult, String sessionId) {
        if (isInterruptRecovery(masterResult)) {
            logger.info("[PIPELINE] MasterAgent 被优雅中断，终止流水线并返回中文提示");
            return Mono.just(buildInterruptRecoveryMsg());
        }
        if (masterResult.getGenerateReason() == GenerateReason.TOOL_SUSPENDED) {
            masterResult.getContentBlocks(ToolUseBlock.class).stream()
                    .filter(t -> UserInteractionTools.TOOL_NAME.equals(t.getName()))
                    .findFirst()
                    .ifPresent(toolUse ->
                            logger.info("[PIPELINE] MasterAgent 进入等待用户输入状态, sessionId={}, toolUseId={}",
                                    sessionId, toolUse.getId()));
        }
        return Mono.just(masterResult);
    }

    /**
     * 从意图识别节点开始执行流水线（跳过 QueryRewritingAgent）。
     *
     * <p>适用于 continuation 场景：当会话已经命中 activeAgent 但希望重新做意图识别时，
     * 直接调用 IntentRecognitionAgent → MasterAgent，避免重复改写。</p>
     *
     * @param inputMessages 用户原始消息列表
     * @param runtimeContext    本次执行的会话上下文（与工具持有的同一实例）
     * @return MasterAgent 的最终回复
     */
    public Mono<Msg> executeFromIntentRecognition(List<Msg> inputMessages, RuntimeContext runtimeContext) {
        String sessionId = runtimeContext.getSessionId();
        String userId = runtimeContext.getUserId();
        IntentRecognitionAgent intentRecognitionAgent = agentRegistry.getAgent(INTENT_RECOGNITION_AGENT_NAME, IntentRecognitionAgent.class);

        String userQuestion = extractLatestUserText(inputMessages);

        return intentRecognitionAgent.call(inputMessages, runtimeContext)
                .flatMap(intentResult -> {
                    if (isInterruptRecovery(intentResult)) {
                        logger.info("[PIPELINE] IntentRecognitionAgent 被优雅中断，终止流水线并返回中文提示");
                        return Mono.just(buildInterruptRecoveryMsg());
                    }
                    String intentJson = intentResult.getTextContent();
                    logger.info("[PIPELINE] 意图识别完成: {}", intentJson);
                    conversationTitleService.updateTitleAsync(sessionId, userId, userQuestion, intentJson);
                    return dispatchByIntent(intentJson, inputMessages, userQuestion, runtimeContext);
                });
    }

    /**
     * 直接执行 MasterAgent，跳过查询改写和意图识别。
     *
     * <p>适用于明确的 continuation 场景：用户只是对 MasterAgent 的待确认内容做简单回应
     * （如“确认”、“继续”），不需要重新识别意图。</p>
     *
     * @param inputMessages 用户原始消息列表
     * @param runtimeContext    本次执行的会话上下文（与工具持有的同一实例）
     * @return MasterAgent 的最终回复
     */
    public Mono<Msg> executeMasterAgentDirectly(List<Msg> inputMessages, RuntimeContext runtimeContext) {
        String sessionId = runtimeContext.getSessionId();
        HarnessAgent masterAgent = masterAgentConfiguration.buildFromSessionState(runtimeContext);

        return masterAgent.call(inputMessages, runtimeContext)
                .flatMap(masterResult -> {
                    if (isInterruptRecovery(masterResult)) {
                        logger.info("[PIPELINE] MasterAgent 被优雅中断，终止流水线并返回中文提示");
                        return Mono.just(buildInterruptRecoveryMsg());
                    }
                    if (masterResult.getGenerateReason() == GenerateReason.TOOL_SUSPENDED) {
                        masterResult.getContentBlocks(ToolUseBlock.class).stream()
                                .filter(t -> UserInteractionTools.TOOL_NAME.equals(t.getName()))
                                .findFirst()
                                .ifPresent(toolUse ->
                                        logger.info("[PIPELINE] MasterAgent 进入等待用户输入状态, sessionId={}, toolUseId={}", sessionId, toolUse.getId())
                                );
                    }
                    return Mono.just(masterResult);
                });
    }

    /**
     * 从消息列表中提取最新一条用户消息的文本内容。
     */
    private String extractLatestUserText(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg.getRole() == MsgRole.USER) {
                String text = msg.getTextContent();
                return text != null ? text.trim() : "";
            }
        }
        String fallback = messages.get(messages.size() - 1).getTextContent();
        return fallback != null ? fallback.trim() : "";
    }

    /**
     * 从 QueryRewritingAgent 的输出中提取 rewritten_question。
     * 如果解析失败，回退到使用原始文本。
     */
    private String parseRewrittenQuestion(String text) {
        try {
            String json = extractJsonBlock(text);
            if (json.isBlank()) {
                return text != null ? text.trim() : "";
            }
            JSONObject obj = JSON.parseObject(json);
            String rewritten = obj.getString("rewritten_question");
            if (rewritten != null && !rewritten.isBlank()) {
                return rewritten.trim();
            }
        } catch (Exception e) {
            logger.warn("[PIPELINE] 解析改写结果失败，使用原始文本: {}", e.getMessage());
        }
        return text != null ? text.trim() : "";
    }

    /**
     * 从可能包含 markdown 代码块的文本中提取 JSON 对象字符串。
     */
    private String extractJsonBlock(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("```")) {
            int start = trimmed.indexOf('{');
            int end = trimmed.lastIndexOf('}');
            if (start >= 0 && end > start) {
                return trimmed.substring(start, end + 1);
            }
        }
        return trimmed;
    }

    /**
     * 构建 IntentRecognitionAgent 的输入：只传入改写后的问题。
     */
    private List<Msg> buildIntentInput(String rewrittenQuestion) {
        Msg msg = Msg.builder()
                .role(MsgRole.USER)
                .name("user")
                .content(TextBlock.builder().text(rewrittenQuestion).build())
                .build();
        return List.of(msg);
    }

    /** Adds pipeline-generated hints to the latest user message as ordinary, explicitly labeled context. */
    private List<Msg> buildMasterInput(List<Msg> originalMessages, String contextQuestion, String intentJson) {
        List<Msg> messages = originalMessages == null
                ? new ArrayList<>()
                : new ArrayList<>(originalMessages);
        if ((contextQuestion == null || contextQuestion.isBlank())
                && (intentJson == null || intentJson.isBlank())) {
            return messages;
        }

        StringBuilder context = new StringBuilder(
                "\n\n[本轮任务上下文，请结合并遵循以下问题理解结果和意图识别结果处理用户请求]\n");
        if (contextQuestion != null && !contextQuestion.isBlank()) {
            context.append("问题理解结果：\n").append(contextQuestion).append('\n');
        }
        if (intentJson != null && !intentJson.isBlank()) {
            context.append("意图识别结果：\n").append(intentJson).append('\n');
        }

        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg message = messages.get(i);
            if (message != null && message.getRole() == MsgRole.USER) {
                List<ContentBlock> content = new ArrayList<>(message.getContent());
                content.add(TextBlock.builder().text(context.toString()).build());
                messages.set(i, message.withContent(content));
                return messages;
            }
        }

        messages.add(Msg.builder()
                .role(MsgRole.USER)
                .name("user")
                .content(TextBlock.builder().text(context.toString().strip()).build())
                .build());
        return messages;
    }

    /**
     * 判断 Agent 返回结果是否为优雅中断恢复提示。
     *
     * <p>AgentScope 被中断后会返回固定英文恢复文本，且当前版本未在 Msg 中标记
     * {@link GenerateReason#INTERRUPTED}，因此需要同时识别文本内容作为兜底。
     */
    private boolean isInterruptRecovery(Msg result) {
        if (result == null) {
            return false;
        }
        if (result.getGenerateReason() == GenerateReason.INTERRUPTED) {
            return true;
        }
        String text = result.getTextContent();
        return text != null && text.trim().equals(DEFAULT_INTERRUPT_RECOVERY_TEXT);
    }

    /**
     * 构建中文中断恢复提示消息。
     */
    private Msg buildInterruptRecoveryMsg() {
        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .name("GoGo助手")
                .content(TextBlock.builder().text(CHINESE_INTERRUPT_RECOVERY_TEXT).build())
                .generateReason(GenerateReason.INTERRUPTED)
                .build();
    }

    // ============== 单意图直跳子智能体支持 ==============

    /**
     * 单意图直跳计划。包含调用子智能体所需的全部信息。
     *
     * @param beanName    Spring 容器中可 {@code context.getBean(name, HarnessAgent.class)} 拉取的 bean 名
     * @param intentCode  primary intent code（如 {@code "policy_query"}），用于日志
     * @param confidence  primary intent confidence（如 {@code "high"} / {@code "medium"} / {@code "low"}）
     * @param targetAgent 原意图 JSON 中的 target_agent（PascalCase），仅用于日志
     */
    private record DirectDispatchPlan(String beanName, String intentCode, String confidence, String targetAgent) {
    }

    /**
     * 解析意图识别结果，判断是否可以跳过 MasterAgent 直接调度具体子智能体。
     *
     * <p>判定条件（全部满足才返回 plan，否则降级到 MasterAgent）：
     * <ol>
     *   <li>JSON 可解析、{@code multi_intent=false}、{@code intents.length==1}；</li>
     *   <li>LLM 输出的 {@code target_agent} 是合法的 Spring bean 名（4 个子智能体之一，排除 masterAgent）；</li>
     *   <li>置信度为 {@code "high"}：中/低置信度保守起见仍走 MasterAgent 进行二次确认，避免直跳错误路由。</li>
     * </ol>
     * @Deprecated link: https://thoughts.aliyun.com/workspaces/6963289eb0fc2e001bb052eb/docs/6a74c140c71a89000194979b
     */
    @Deprecated
    private Optional<DirectDispatchPlan> tryPlanDirectDispatch(String intentJson) {
        if (intentJson == null || intentJson.isBlank()) {
            return Optional.empty();
        }
        try {
            String json = extractJsonBlock(intentJson);
            JSONObject obj = JSON.parseObject(json);
            if (obj == null) {
                return Optional.empty();
            }
            Boolean multi = obj.getBoolean("multi_intent");
            if (Boolean.TRUE.equals(multi)) {
                logger.debug("[PIPELINE] multi_intent=true，不走直跳");
                return Optional.empty();
            }
            JSONArray intents = obj.getJSONArray("intents");
            if (intents == null || intents.size() != 1) {
                return Optional.empty();
            }
            JSONObject primary = intents.getJSONObject(0);
            if (primary == null) {
                return Optional.empty();
            }
            String targetAgent = primary.getString("target_agent");
            String confidence = primary.getString("confidence");
            String intentCode = primary.getString("intent");

            // 保守策略：仅高置信度才直跳，中/低置信度一律走 MasterAgent 二次确认。
            // LLM 输出的 "low" 在子智能体路由上仍然可能召错 Agent（例如把行程规划误识为机票查询），
            // 多一次 LLM 推理的代价远低于一次错误路由。
            if (!IntentRecognitionResult.Confidence.HIGH.name().equalsIgnoreCase(confidence)) {
                logger.info("[PIPELINE] 单意图 confidence={} 非 high，保守起见仍走 MasterAgent (intent={})",
                        confidence, intentCode);
                return Optional.empty();
            }

            // LLM 输出的 target_agent 必须直接命中 4 个子智能体 bean 之一。
            // 之所以用白名单而不是 containsBean，是因为 masterAgent 也是 ReActAgent bean，
            // 单纯 containsBean 会把"跳过 MasterAgent 路由到 MasterAgent"这种退化路径也放行。
            if (targetAgent == null || !DISPATCHABLE_BEAN_NAMES.contains(Character.toLowerCase(targetAgent.charAt(0)) + targetAgent.substring(1))) {
                logger.info("[PIPELINE] target_agent={} 不可直跳（不在子智能体白名单中），走 MasterAgent", targetAgent);
                return Optional.empty();
            }

            return Optional.of(new DirectDispatchPlan(targetAgent, intentCode, confidence, targetAgent));
        } catch (Exception e) {
            logger.warn("[PIPELINE] 解析意图 JSON 失败，降级到 MasterAgent: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 按计划直接调用具体子智能体，跳过 MasterAgent。
     *
     * <p>本方法复用了子智能体上原有的 middlewares（Progress / SessionPersistence /
     * ActiveAgentPersistence / ToolCircuitBreaker），因此：
     * <ul>
     *   <li>中断语义与原逻辑一致（{@link AgentExecutionRegistry} 注册/注销）；</li>
     *   <li>多轮对话状态由 AgentScope 的 {@code AgentStateStore} 按 Agent 名空间持久化；</li>
     *   <li>进度事件、Human-in-the-Loop 提示等由子智能体自己触发。</li>
     * </ul>
     * @Deprecated link: https://thoughts.aliyun.com/workspaces/6963289eb0fc2e001bb052eb/docs/6a74c140c71a89000194979b
     */
    @Deprecated
    private Mono<Msg> dispatchSubAgentDirectly(DirectDispatchPlan plan, List<Msg> originalMessages,
                                               String rewrittenQuestion, RuntimeContext runtimeContext) {
        String sessionId = runtimeContext.getSessionId();
        final HarnessAgent subAgent;
        try {
            subAgent = agentRegistry.getAgent(plan.beanName(), HarnessAgent.class, runtimeContext);
        } catch (Exception e) {
            logger.error("[PIPELINE] 直跳获取子智能体 bean={} 失败，降级到 MasterAgent: {}",
                    plan.beanName(), e.getMessage());
            return executeMasterAgentDirectly(originalMessages, runtimeContext);
        }

        List<Msg> subAgentInput = buildSubAgentInput(originalMessages, rewrittenQuestion);
        return subAgent.call(subAgentInput, runtimeContext)
                .flatMap(result -> {
                    if (isInterruptRecovery(result)) {
                        logger.info("[PIPELINE] 直跳 {} 被优雅中断，终止流水线并返回中文提示", plan.beanName());
                        return Mono.just(buildInterruptRecoveryMsg());
                    }
                    if (result.getGenerateReason() == GenerateReason.TOOL_SUSPENDED) {
                        result.getContentBlocks(ToolUseBlock.class).stream()
                                .filter(t -> UserInteractionTools.TOOL_NAME.equals(t.getName()))
                                .findFirst()
                                .ifPresent(toolUse -> logger.info(
                                        "[PIPELINE] 直跳 {} 进入等待用户输入状态, sessionId={}, toolUseId={}",
                                        plan.beanName(), sessionId, toolUse.getId()));
                    }
                    return Mono.just(result);
                });
    }

    /**
     * 为子智能体构建输入消息。
     *
     * <p>子智能体都有自己独立的 system prompt（{@code info-agent-system.md} 等），
     * 不需要再像 MasterAgent 那样把 intent JSON 作为 SYSTEM 上下文传入——子智能体
     * 不知道也不需要知道有这个 JSON。</p>
     *
     * <p>这里仅在多轮上下文中插入"改写后的问题"作为轻量用户上下文，避免将原始 user message
     * （可能含"它""那个"等指代）直接发给子智能体造成歧义。AgentScope 2 不允许把 SYSTEM 消息放进 call 输入列表。</p>
     */
    private List<Msg> buildSubAgentInput(List<Msg> originalMessages, String rewrittenQuestion) {
        List<Msg> messages = new ArrayList<>();
        if (rewrittenQuestion != null && !rewrittenQuestion.isBlank()) {
            messages.add(Msg.builder()
                    .role(MsgRole.USER)
                    .name("user")
                    .content(TextBlock.builder().text("改写后的问题：\n" + rewrittenQuestion).build())
                    .build());
        }
        if (originalMessages != null) {
            messages.addAll(originalMessages);
        }
        return messages;
    }

    /**
     * 为问题改写智能体构建输入：从 chat_message 表加载最近 N 条跨 Agent 对话历史，
     * 转换为 Msg 并拼接到本轮用户输入之前。
     *
     * <p>chat_message 由 ChatController 在请求入口统一写入，包含所有角色（user / agent / system）
     * 的消息，天然完整。首次对话时无历史记录，仅传入本轮用户输入。</p>
     *
     * @param inputMessages 本轮用户输入消息
     * @param sessionId      会话 ID
     * @return 拼接了历史上下文的消息列表
     */
    private List<Msg> buildRewriteInput(List<Msg> inputMessages, String sessionId) {
        List<Msg> messages = new ArrayList<>();
        try {
            // 因为当前轮用户的输入，在chatController里面已经save到chat_message表，所以这里需要加1，保证能查询到历史的RECENT_MESSAGE_LIMIT条记录
            List<ChatMessage> history = chatHistoryService.findRecentMessages(sessionId, RECENT_MESSAGE_LIMIT + 1);
            if (!history.isEmpty()) {
                logger.debug("[PIPELINE] 已加载 {} 条 chat_message 历史用于问题改写 sessionId={}",
                        history.size(), sessionId);
            }
            for (ChatMessage msg : history) {
                String content = msg.getContent();
                if (content == null || content.isBlank()) {
                    continue;
                }
                MsgRole role = "user".equalsIgnoreCase(msg.getRole()) ? MsgRole.USER : MsgRole.ASSISTANT;
                messages.add(Msg.builder()
                        .role(role)
                        .name("user".equalsIgnoreCase(msg.getRole()) ? "user" : "assistant")
                        .content(TextBlock.builder().text(content).build())
                        .build());
            }
        } catch (Exception e) {
            logger.warn("[PIPELINE] 加载 chat_message 历史失败，仅使用本轮输入 sessionId={}: {}",
                    sessionId, e.getMessage());
        }
        return messages;
    }
}
