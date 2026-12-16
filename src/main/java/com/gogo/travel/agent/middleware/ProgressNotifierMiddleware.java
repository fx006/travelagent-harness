package com.gogo.travel.agent.middleware;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.gogo.travel.agent.common.TravelDataNormalizer;
import com.gogo.travel.agent.registry.SseEmitterRegistry;
import com.gogo.travel.config.sensitive.SensitiveMasker;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static com.gogo.travel.agent.context.AgentRuntimeContextFactory.chatSessionId;

/**
 * 监听 Agent 执行生命周期，通过 {@link SseEmitter} 向前端实时推送四类 SSE 事件：
 * <ul>
 *   <li>{@code progress}    —— agent 启停 / 工具调用进度</li>
 *   <li>{@code thinking}    —— agent 推理增量文本；分析类 Agent 的最终格式化结果</li>
 *   <li>{@code plan_update} —— ASJ 任务列表变化（由内置 {@code todo_write} 更新）</li>
 *   <li>{@code travel_data} —— 从工具结果中识别到的酒店 / 机票 / 火车票等可展示数据</li>
 * </ul>
 *
 * @author Hollis
 */
public class ProgressNotifierMiddleware implements MiddlewareBase {

    private static final Logger logger = LoggerFactory.getLogger(ProgressNotifierMiddleware.class);

    // ============ 常量：Agent / 工具 元数据 ============

    /** Agent 名称 → 中文标签 */
    private static final Map<String, String> AGENT_LABELS = Map.of(
            "MasterAgent", "智能中枢",
            "QueryRewritingAgent", "查询改写",
            "IntentRecognitionAgent", "意图识别",
            "ItineraryPlanAgent", "行程规划",
            "ItineraryReviewAgent", "行程审核",
            "ItineraryManageAgent", "行程管理",
            "ReimbursementAgent", "报销处理",
            "InfoAgent", "信息查询"
    );

    /** 流水线分析类 Agent：LLM 输出为 JSON，需累积后统一格式化推送，而非原始流式推送 */
    private static final Set<String> ANALYSIS_AGENTS = Set.of("QueryRewritingAgent", "IntentRecognitionAgent");

    /** 子 Agent 代理工具：其自身会产生独立进度，此处不再作为工具条目上报 */
    private static final Set<String> AGENT_TOOLS = Set.of(
            "agent_spawn", "agent_send"
    );

    /** 任务列表工具：其状态已通过 plan_update 呈现，避免和工具条目重复展示 */
    private static final Set<String> PLAN_TOOLS = Set.of("todo_write");

    /** Human-in-the-Loop 工具：前端通过 user_interaction 事件单独渲染，不走进度条目 */
    private static final Set<String> HITL_TOOLS = Set.of("ask_user");

    /** 工具名 → 中文标签 */
    private static final Map<String, String> TOOL_LABELS = Map.ofEntries(
            // 差旅政策
            Map.entry("check_travel_policy", "核对差旅政策"),
            Map.entry("query_travel_policy", "查询差旅政策"),
            // 差旅申请 / 审批
            Map.entry("query_travel_order", "查询差旅申请"),
            Map.entry("query_travel_orders", "查询差旅单列表"),
            Map.entry("query_travel_order_by_order_id", "查询差旅单详情"),
            Map.entry("modify_travel_order", "修改出差申请"),
            Map.entry("cancel_travel_order", "取消出差申请"),
            Map.entry("submit_travel_approval", "提交审批申请"),
            Map.entry("query_approval_status", "查询审批进度"),
            Map.entry("check_travel_order_conflicts", "检查行程冲突"),
            Map.entry("check_travel_time_validity", "检查行程时间有效性"),
            Map.entry("check_travel_order_approval", "检查审批状态"),
            // 预订
            Map.entry("query_booking_record", "查询预订记录"),
            Map.entry("cancel_booking", "取消预订"),
            Map.entry("clone_itinerary", "克隆历史行程"),
            // 路由 / 长期记忆
            Map.entry("retrieveFromMemory", "回忆您的偏好"),
            Map.entry("recordToMemory", "记住您的偏好"),
            // 用户信息
            Map.entry("query_user_base_location", "查询常驻城市"),
            Map.entry("update_user_base_location", "更新常驻城市"),
            Map.entry("query_user_contact_info", "查询联系人信息"),
            Map.entry("update_user_contact_info", "更新联系人信息"),
            // 行程
            Map.entry("review_planner_result", "审核出行方案"),
            Map.entry("review_itinerary", "多维审核出行方案"),
            Map.entry("get_candidates", "查询行程候选数据"),
            Map.entry("get_proposals", "查询规划方案"),
            // 目的地信息
            Map.entry("query_weather", "查询城市天气"),
            Map.entry("query_destination_news", "查询城市资讯"),
            // 报销
            Map.entry("ocr_invoice", "识别发票"),
            Map.entry("generate_expense_report", "生成报销单"),
            Map.entry("submit_reimbursement", "提交报销申请"),
            // 服务连接 / 密钥
            Map.entry("check_flight_api_key", "检查机票服务连接"),
            Map.entry("save_flight_api_key", "保存机票服务密钥"),
            Map.entry("check_tuniu_api_key", "检查途牛服务连接"),
            Map.entry("save_tuniu_api_key", "保存途牛服务密钥"),
            // 签证（Orizn Visa MCP）
            Map.entry("quick_visa_check", "快速签证检查"),
            Map.entry("check_visa_requirement", "查询签证详细要求"),
            Map.entry("get_all_destinations", "查询可办签国家"),
            Map.entry("get_visa_changes", "查询签证政策变更"),
            Map.entry("check_transit_visa", "查询中转签证规则"),
            Map.entry("get_coverage_stats", "查询签证数据覆盖"),
            // 知识库 / 技能 / 系统
            Map.entry("search_travel_knowledge", "查询差旅知识"),
            Map.entry("search_attraction_knowledge", "查询景点知识"),
            Map.entry("load_skill_through_path", "启用专业技能"),
            Map.entry("execute_shell_command", "执行查询操作"),
            Map.entry("write_text_file", "保存文件"),
            Map.entry("save_plan_html ", "保存方案"),
            Map.entry("request_agent_handoff", "用户请求转交"),
            Map.entry("plan_itinerary", "规划往返行程")
    );

    /** Skill ID → 中文标签（用于 load_skill_through_path 工具的参数解析） */
    private static final Map<String, String> SKILL_LABELS = Map.ofEntries(
            Map.entry("flight-manager_classpath-skills", "Skill：机票查询"),
            Map.entry("rolling-go-hotel_classpath-skills", "Skill：酒店查询"),
            Map.entry("reimbursement_classpath-skills", "Skill：报销处理"),
            Map.entry("tuniu-cli_classpath-skills", "Skill：途牛旅行服务"),
            Map.entry("html-plan_classpath-skills", "Skill：方案生成"),
            Map.entry("flyai_classpath-skills", "Skill：飞猪旅行服务"),
            // 兼容不带 _classpath-skills 后缀的纯 skillId 形式
            Map.entry("flight-manager", "机票查询"),
            Map.entry("rolling-go-hotel", "酒店查询"),
            Map.entry("reimbursement", "报销处理"),
            Map.entry("tuniu-cli", "途牛旅行服务"),
            Map.entry("html-plan", "Skill：方案生成"),
            Map.entry("flyai", "智能机票助手")
    );

    /** 意图 ID → 中文（用于 IntentRecognitionAgent 结果格式化） */
    private static final Map<String, String> INTENT_LABELS = Map.ofEntries(
            Map.entry("itinerary_planning", "行程规划"),
            Map.entry("flight_booking", "机票预订"),
            Map.entry("hotel_booking", "酒店预订"),
            Map.entry("train_booking", "高铁预订"),
            Map.entry("reimbursement", "报销处理"),
            Map.entry("travel_order_query", "订单查询"),
            Map.entry("approval", "审批申请"),
            Map.entry("info_query", "信息查询"),
            Map.entry("cancel_order", "取消订单"),
            Map.entry("modify_order", "修改订单")
    );

    /** 置信度 → 中文 */
    private static final Map<String, String> CONFIDENCE_LABELS = Map.of("high", "高", "medium", "中", "low", "低");

    /** 工具执行结果文本推送上限（字符数），超出截断 */
    private static final int RESULT_TEXT_MAX_LENGTH = 800;
    /** 工具入参 JSON 推送上限（字符数），超出截断 */
    private static final int ARGUMENTS_TEXT_MAX_LENGTH = 500;
    /** travel_data 事件每次最多展示的条目数 */
    private static final int TRAVEL_DATA_MAX_ITEMS = 5;

    // ============ 依赖与运行时状态 ============

    private final SseEmitterRegistry emitterRegistry;
    private final TravelDataNormalizer travelDataNormalizer = new TravelDataNormalizer();

    private final ConcurrentHashMap<String, StringBuilder> resultTextByCall = new ConcurrentHashMap<>();

    public ProgressNotifierMiddleware(SseEmitterRegistry emitterRegistry) {
        this.emitterRegistry = emitterRegistry;
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                   Function<AgentInput, Flux<AgentEvent>> next) {
        String sessionId = chatSessionId(ctx);
        String agentName = agent != null ? agent.getName() : "unknown";
        SseEmitter emitter = sessionId != null ? emitterRegistry.get(sessionId) : null;
        if (emitter != null) {
            String label = AGENT_LABELS.getOrDefault(agentName, agentName);
            sendProgress(emitter, buildAgentEvent("agent_start", agentName, label + " 处理中"));
        }
        return next.apply(input).doOnNext(event -> {
            if (emitter == null) {
                return;
            }
            try {
                if (event instanceof AgentResultEvent) {
                    String label = AGENT_LABELS.getOrDefault(agentName, agentName);
                    sendProgress(emitter, buildAgentEvent("agent_done", agentName, label + " 已完成"));
                    if (ANALYSIS_AGENTS.contains(agentName) && event instanceof AgentResultEvent resultEvent
                            && resultEvent.getResult() != null) {
                        String formatted = formatAnalysisResult(agentName, resultEvent.getResult().getTextContent());
                        if (formatted != null && !formatted.isBlank()) {
                            sendThinking(emitter, agentName, formatted);
                        }
                    }
                } else if (event instanceof TextBlockDeltaEvent delta && !ANALYSIS_AGENTS.contains(agentName)) {
                    sendThinking(emitter, agentName, delta.getDelta());
                }
            } catch (Exception e) {
                logger.warn("[PROGRESS] 发送 Agent 进度失败 sessionId={}, agent={}: {}", sessionId, agentName, e.getMessage());
            }
        });
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        String agentName = agent != null ? agent.getName() : "unknown";
        String sessionId = chatSessionId(ctx);
        SseEmitter emitter = sessionId != null ? emitterRegistry.get(sessionId) : null;
        if (emitter != null && !ANALYSIS_AGENTS.contains(agentName)) {
            sendThinkingRoundStart(emitter, agentName);
        }
        return next.apply(input);
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        String agentName = agent != null ? agent.getName() : "unknown";
        String sessionId = chatSessionId(ctx);
        SseEmitter emitter = sessionId != null ? emitterRegistry.get(sessionId) : null;
        if (emitter != null && input.toolCalls() != null) {
            input.toolCalls().forEach(call -> {
                resultTextByCall.put(call.getId(), new StringBuilder());
                if (isProgressReportableTool(call.getName())) {
                    sendProgress(emitter, buildToolEvent("tool_call", agentName, call, null));
                }
            });
        }
        return next.apply(input).doOnNext(event -> {
            if (event instanceof io.agentscope.core.event.ToolResultTextDeltaEvent delta) {
                StringBuilder text = resultTextByCall.get(delta.getToolCallId());
                if (text != null && delta.getDelta() != null) {
                    text.append(delta.getDelta());
                }
            } else if (event instanceof ToolResultEndEvent ended) {
                StringBuilder text = resultTextByCall.remove(ended.getToolCallId());
                if (emitter != null && "todo_write".equals(ended.getToolCallName())) {
                    AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
                    List<Task> tasks = state != null && state.getTasksContext() != null
                            ? state.getTasksContext().getTasks() : List.of();
                    sendPlanUpdate(sessionId, agentName, tasks);
                }
                if (emitter == null || !isProgressReportableTool(ended.getToolCallName())) {
                    return;
                }
                ToolUseBlock call = input.toolCalls() == null ? null : input.toolCalls().stream()
                        .filter(candidate -> java.util.Objects.equals(candidate.getId(), ended.getToolCallId()))
                        .findFirst().orElse(null);
                if (call != null) {
                    String fullResult = text == null ? null : text.toString();
                    String result = fullResult;
                    if (fullResult != null && fullResult.length() > RESULT_TEXT_MAX_LENGTH) {
                        result = fullResult.substring(0, RESULT_TEXT_MAX_LENGTH) + "\n...已截断";
                    }
                    sendProgress(emitter, buildToolEvent("tool_done", agentName, call, result));
                    if (fullResult != null) {
                        tryEmitTravelData(emitter, fullResult, call.getName());
                    }
                }
            }
        });
    }

    // ============ 工具过滤 ============

    /**
     * 判断该工具是否应该作为普通进度条目上报。
     * 排除三类：子 Agent 代理（有独立进度）、Plan 内部工具（走 plan_update）、HITL（走 user_interaction）。
     */
    private static boolean isProgressReportableTool(String toolName) {
        return !AGENT_TOOLS.contains(toolName)
                && !PLAN_TOOLS.contains(toolName)
                && !HITL_TOOLS.contains(toolName);
    }

    // ============ 分析类 Agent thinking 输出 ============

    private String formatAnalysisResult(String agentName, String rawText) {
        try {
            JSONObject json = parseJsonFromText(rawText);
            if (json == null) {
                return null;
            }
            return switch (agentName) {
                case "QueryRewritingAgent" -> formatQueryRewriting(json);
                case "IntentRecognitionAgent" -> formatIntentRecognition(json);
                default -> null;
            };
        } catch (Exception e) {
            logger.debug("[PROGRESS] 格式化分析结果失败 agent={}: {}", agentName, e.getMessage());
            return null;
        }
    }

    /** 从文本中解析第一个 JSON 对象；直接解析失败时尝试截取 {@code {...}} 片段。 */
    private JSONObject parseJsonFromText(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.trim();
        try {
            return JSON.parseObject(trimmed);
        } catch (Exception ignored) {
            int start = trimmed.indexOf('{');
            int end = trimmed.lastIndexOf('}');
            if (start >= 0 && end > start) {
                try {
                    return JSON.parseObject(trimmed.substring(start, end + 1));
                } catch (Exception e) {
                    logger.debug("[PROGRESS] JSON 提取失败: {}", e.getMessage());
                }
            }
            return null;
        }
    }

    /** 格式化 QueryRewritingAgent 结果：「[全新问题标签] + 原因 + 改写结果」 */
    private String formatQueryRewriting(JSONObject json) {
        StringBuilder sb = new StringBuilder();
        if (Boolean.FALSE.equals(json.getBoolean("related"))) {
            sb.append("《全新问题，与历史对话无关》\n");
        }
        String reason = json.getString("reason");
        if (reason != null && !reason.isBlank()) {
            sb.append("原因：").append(reason.trim()).append("\n");
        }
        String rewritten = json.getString("rewritten_question");
        if (rewritten != null && !rewritten.isBlank()) {
            sb.append("改写结果：").append(rewritten.trim());
        }
        return sb.toString().trim();
    }

    /** 格式化 IntentRecognitionAgent 结果：「识别结果：意图1（置信度）[、意图2...] + 原因」 */
    private String formatIntentRecognition(JSONObject json) {
        StringBuilder sb = new StringBuilder();
        JSONArray intents = json.getJSONArray("intents");
        if (intents != null && !intents.isEmpty()) {
            sb.append("识别结果：");
            for (int i = 0; i < intents.size(); i++) {
                JSONObject intent = intents.getJSONObject(i);
                if (i > 0) {
                    sb.append("、");
                }
                String intentId = intent.getString("intent");
                sb.append(INTENT_LABELS.getOrDefault(intentId, intentId));
                String confidence = intent.getString("confidence");
                if (confidence != null) {
                    sb.append("（置信度：")
                            .append(CONFIDENCE_LABELS.getOrDefault(confidence, confidence))
                            .append("）");
                }
            }
            sb.append("\n");
        }
        String overallReason = json.getString("overall_reason");
        if (overallReason != null && !overallReason.isBlank()) {
            sb.append("原因：").append(overallReason.trim());
        }
        return sb.toString().trim();
    }

    // ============ SSE 事件构建 ============

    private Map<String, String> buildAgentEvent(String type, String agentName, String message) {
        Map<String, String> data = new HashMap<>();
        data.put("type", type);
        data.put("stepId", "agent_" + agentName);
        data.put("agentName", agentName);
        data.put("message", message);
        return data;
    }

    private Map<String, String> buildToolEvent(String type, String agentName, ToolUseBlock toolUse, String result) {
        String toolName = toolUse.getName();
        String label = resolveToolLabel(toolUse);
        String message = "tool_done".equals(type) ? label + " 完成" : label;

        Map<String, String> data = new HashMap<>();
        data.put("type", type);
        data.put("stepId", "tool_" + toolUse.getId());
        data.put("agentName", agentName);
        data.put("toolName", toolName);
        data.put("message", message);
        if (result != null && !result.isBlank()) {
            data.put("result", result);
        }
        String arguments = extractToolArguments(toolUse);
        if (arguments != null) {
            data.put("arguments", arguments);
        }
        return data;
    }

    /** 返回工具的中文展示标签，{@code load_skill_through_path} 特殊处理为具体 Skill 名。 */
    private String resolveToolLabel(ToolUseBlock toolUse) {
        String toolName = toolUse.getName();
        if ("load_skill_through_path".equals(toolName)) {
            return resolveSkillLabel(toolUse);
        }
        return TOOL_LABELS.getOrDefault(toolName, toolName);
    }

    /**
     * 从 {@code load_skill_through_path} 参数中提取 skillId，映射为中文 Skill 名称。
     * 参数形如 {@code {"skillId":"tuniu-cli","path":"SKILL.md"}}，兼容 {@code skill_id} / {@code path} 兜底。
     */
    private String resolveSkillLabel(ToolUseBlock toolUse) {
        try {
            Object raw = toolUse.getInput();
            if (raw == null) {
                return "加载技能";
            }
            JSONObject json = (raw instanceof String s)
                    ? JSON.parseObject(s)
                    : JSON.parseObject(JSON.toJSONString(raw));

            String skillId = json.getString("skillId");
            if (skillId == null) {
                skillId = json.getString("skill_id");
            }
            if (skillId == null) {
                String path = json.getString("path");
                if (path != null) {
                    // 路径如 "skills/intent-recognition/SKILL.md" 或 "intent-recognition"
                    String[] parts = path.replace("\\", "/").split("/");
                    skillId = parts[parts.length > 1 ? parts.length - 2 : 0];
                    if ("SKILL.md".equalsIgnoreCase(skillId)) {
                        skillId = null;
                    }
                }
            }
            if (skillId != null) {
                return SKILL_LABELS.getOrDefault(skillId.toLowerCase(), skillId);
            }
        } catch (Exception e) {
            logger.debug("[PROGRESS] 解析 load_skill_through_path 参数失败: {}", e.getMessage());
        }
        return "加载技能";
    }

    /** 序列化工具入参为 JSON 字符串，超长截断。 */
    private String extractToolArguments(ToolUseBlock toolUse) {
        try {
            Object input = toolUse.getInput();
            if (input == null) {
                return null;
            }
            String json = (input instanceof String s) ? s : JSON.toJSONString(input);
            if (json == null || json.isBlank() || "{}".equals(json.trim())) {
                return null;
            }
            return json.length() > ARGUMENTS_TEXT_MAX_LENGTH
                    ? json.substring(0, ARGUMENTS_TEXT_MAX_LENGTH) + "...已截断"
                    : json;
        } catch (Exception e) {
            logger.debug("[PROGRESS] 序列化工具入参失败: {}", e.getMessage());
            return null;
        }
    }

    // ============ SSE 事件发送 ============

    private void sendProgress(SseEmitter emitter, Map<String, String> data) {
        // 进度事件可能带手机号、身份证、API Key 等敏感字段，出口统一脱敏
        writeMaskedEvent(emitter, "progress", data, "PROGRESS");
    }

    private void sendThinking(SseEmitter emitter, String agentName, String text) {
        Map<String, String> data = new HashMap<>();
        data.put("agentName", agentName);
        data.put("text", text);
        writeMaskedEvent(emitter, "thinking", data, "THINKING");
    }

    /**
     * 向前端发送"思考新一轮开始"信号，前端会在 {@code thinkingByAgent[agentName]} 数组中插入
     * 新的空字符串，实现多轮思考分割展示。
     */
    private void sendThinkingRoundStart(SseEmitter emitter, String agentName) {
        Map<String, String> data = new HashMap<>();
        data.put("agentName", agentName);
        data.put("roundStart", "true");
        writeMaskedEvent(emitter, "thinking", data, "THINKING");
    }

    /**
     * 序列化 → 脱敏 → 通过 emitter 发送。异常向上抛出，调用方决定日志与降级策略。
     */
    private void sendRawEvent(SseEmitter emitter, String eventName, Object data) throws IOException {
        String masked = SensitiveMasker.mask(JSON.toJSONString(data));
        emitter.send(SseEmitter.event().name(eventName).data(masked));
    }

    /**
     * 统一 SSE 出口：调用 {@link #sendRawEvent} 并吞掉常见的断连异常。
     *
     * <p>所有对前端可见的 progress / thinking 事件都应经过此方法，避免手机号、身份证、
     * 银行卡号、邮箱、API Key、KV 秘钥等敏感字段外泄。{@link SensitiveMasker} 使用带边界的
     * 正则匹配 + 值级脱敏策略，替换后的字符串仍是合法 JSON。</p>
     */
    private void writeMaskedEvent(SseEmitter emitter, String eventName, Object data, String logTag) {
        try {
            sendRawEvent(emitter, eventName, data);
        } catch (IllegalStateException e) {
            // emitter 已完成（客户端断开 / 超时），静默忽略
            logger.debug("[{}] 发送失败，emitter 已完成: {}", logTag, e.getMessage());
        } catch (IOException e) {
            logger.debug("[{}] 发送失败（网络异常）: {}", logTag, e.getMessage());
        }
    }

    // ============ ASJ 任务列表变化推送 ============

    /**
     * 当 ASJ 的 todo_write 工具更新任务列表时，
     * 通过 SSE 向前端推送 {@code plan_update} 事件，包含当前任务列表及其状态。
     *
     * <p>事件 JSON 格式：
     * <pre>
     * {
     *   "type": "plan_update",
     *   "agentName": "ItineraryPlanAgent",
     *   "planName": "行程规划",
     *   "tasks": [
     *     { "idx": 0, "name": "搜索航班", "state": "done" },
     *     { "idx": 1, "name": "搜索酒店", "state": "in_progress" },
     *     { "idx": 2, "name": "预订机票", "state": "todo" }
     *   ]
     * }
     * </pre>
     */
    public void sendPlanUpdate(String sessionId, String agentName, List<Task> tasks) {
        if (sessionId == null) {
            return;
        }
        SseEmitter emitter = emitterRegistry.get(sessionId);
        if (emitter == null) {
            return;
        }

        Map<String, Object> data = new HashMap<>();
        data.put("type", "plan_update");
        data.put("agentName", agentName != null ? agentName : "MasterAgent");
        data.put("planName", "处理用户的多项请求");
        data.put("tasks", buildPlanTasks(tasks));

        try {
            // 计划/任务名理论上不含敏感字段，但仍走统一脱敏出口，防御性覆盖
            sendRawEvent(emitter, "plan_update", data);
            logger.debug("[PLAN_UPDATE] 已推送任务列表 sessionId={}, tasks={}",
                    sessionId, tasks != null ? tasks.size() : 0);
        } catch (IllegalStateException e) {
            logger.debug("[PLAN_UPDATE] 发送失败，emitter 已完成: {}", e.getMessage());
        } catch (IOException e) {
            logger.debug("[PLAN_UPDATE] 发送失败（网络异常）: {}", e.getMessage());
        }
    }

    private List<Map<String, Object>> buildPlanTasks(List<Task> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>(tasks.size());
        for (int i = 0; i < tasks.size(); i++) {
            Task taskState = tasks.get(i);
            Map<String, Object> task = new HashMap<>();
            task.put("idx", i);
            Object displayName = taskState.getMetadata() != null
                    ? taskState.getMetadata().get("displayName") : null;
            task.put("name", displayName instanceof String name && !name.isBlank()
                    ? name : taskState.getSubject() != null ? taskState.getSubject() : "");
            task.put("state", mapTaskState(taskState.getState()));
            result.add(task);
        }
        return result;
    }

    private String mapTaskState(Task.State state) {
        if (state == null) {
            return "todo";
        }
        return switch (state) {
            case PENDING -> "todo";
            case IN_PROGRESS -> "in_progress";
            case COMPLETED -> "done";
        };
    }

    // ============ 旅行搜索结果识别与推送 ============

    /**
     * 尝试从工具执行结果中识别酒店 / 机票 / 火车票等搜索结果，通过 {@link TravelDataNormalizer}
     * 统一归一化为 {@code {type, items}} 格式，并向前端推送 {@code travel_data} 事件以卡片形式展示。
     * <p>已兼容：flyai、rolling-go-hotel、tuniu-cli、flight-manager 等技能输出。
     */
    private void tryEmitTravelData(SseEmitter emitter, String fullText, String toolName) {
        if (fullText == null || fullText.isBlank()) {
            return;
        }

        try {
            JSONObject payload = travelDataNormalizer.normalize(fullText);
            if (payload == null || payload.isEmpty()) {
                logger.info("[TRAVEL_DATA] tool={} 未识别为可展示旅行数据，原始文本长度={}",
                        toolName, fullText.length());
                return;
            }

            // 最多只展示前 TRAVEL_DATA_MAX_ITEMS 条，避免卡片过长
            JSONArray items = payload.getJSONArray("items");
            if (items != null && items.size() > TRAVEL_DATA_MAX_ITEMS) {
                JSONArray trimmed = new JSONArray();
                for (int i = 0; i < TRAVEL_DATA_MAX_ITEMS; i++) {
                    trimmed.add(items.get(i));
                }
                payload.put("items", trimmed);
            }

            // 卡片里可能有联系人电话、证件号等敏感字段，走统一脱敏出口
            sendRawEvent(emitter, "travel_data", payload);
            logger.info("[TRAVEL_DATA] tool={} 已推送 {} 条 {} 搜索结果",
                    toolName, payload.getJSONArray("items").size(), payload.getString("type"));
        } catch (IllegalStateException e) {
            logger.debug("[TRAVEL_DATA] 发送失败，emitter 已完成: {}", e.getMessage());
        } catch (Exception e) {
            logger.warn("[TRAVEL_DATA] tool={} 解析或发送失败: {}", toolName, e.getMessage());
        }
    }

}
