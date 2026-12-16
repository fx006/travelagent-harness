package com.gogo.travel.agent.middleware;

import com.gogo.travel.agent.context.AgentRuntimeContextData;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.gogo.travel.business.booking.entity.BookingRecord;
import com.gogo.travel.business.booking.entity.BookingStatus;
import com.gogo.travel.business.booking.entity.BookingType;
import com.gogo.travel.business.booking.repo.BookingRecordRepository;
import com.gogo.travel.agent.registry.SseEmitterRegistry;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import static com.gogo.travel.agent.context.AgentRuntimeContextFactory.chatSessionId;

/**
 * 预订记录自动落库 Middleware。
 *
 * <p>监听 acting 事件流：当 {@code execute_shell_command} 执行的是预订相关命令且返回成功时：
 * <ul>
 *   <li><b>下单类</b>（tuniu 机票/酒店/火车票下单）：解析 CLI stdout 中的外部单号与状态，组装
 *       {@link BookingRecord} 落库；</li>
 *   <li><b>取消类</b>（tuniu 机票/火车票 cancelOrder）：按外部单号定位已有记录，状态同步为
 *       {@link BookingStatus#CANCELLED}。</li>
 * </ul>
 * 「修改」在 tuniu CLI 无独立命令，本质是取消 + 重新下单，已被上述两类覆盖。对 LLM 完全透明，不占用 token。</p>
 *
 * <p>各平台返回结构差异收敛在本 Middleware（Java 侧适配），skill 保持工具无关。</p>
 *
 * @author Hollis
 */
@Component
public class BookingPersistenceMiddleware implements MiddlewareBase {

    private static final Logger logger = LoggerFactory.getLogger(BookingPersistenceMiddleware.class);

    private static final String SHELL_TOOL_NAME = "execute_shell_command";

    /** 途牛平台标识（与途牛 API Key middleware 使用的 provider 标识一致） */
    private static final String PLATFORM_TUNIU = "tuniu-cli";

    // ── CLI 命令模式匹配：用于识别下单/取消操作 ────────────────────
    private static final String CMD_FLIGHT_CREATE = "call flight saveOrder";
    private static final String CMD_HOTEL_CREATE = "call hotel tuniuHotelCreateOrder";
    private static final String CMD_TRAIN_CREATE = "call train bookTrain";
    private static final String CMD_FLIGHT_CANCEL = "call flight cancelOrder";
    private static final String CMD_TRAIN_CANCEL = "call train cancelOrder";
    private final Map<String, StringBuilder> resultTextByCall = new ConcurrentHashMap<>();

    @Autowired
    private BookingRecordRepository bookingRecordRepository;

    @Autowired
    private SseEmitterRegistry emitterRegistry;

    @Override
    public int order() {
        return 80;
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                    Function<ActingInput, Flux<AgentEvent>> next) {
        List<ToolUseBlock> calls = input.toolCalls();
        if (calls != null) {
            calls.forEach(call -> resultTextByCall.put(call.getId(), new StringBuilder()));
        }
        return next.apply(input).doOnNext(event -> {
            if (event instanceof ToolResultTextDeltaEvent delta) {
                StringBuilder text = resultTextByCall.get(delta.getToolCallId());
                if (text != null && delta.getDelta() != null) {
                    text.append(delta.getDelta());
                }
            } else if (event instanceof ToolResultEndEvent ended) {
                StringBuilder text = resultTextByCall.remove(ended.getToolCallId());
                ToolUseBlock call = calls == null ? null : calls.stream()
                        .filter(candidate -> java.util.Objects.equals(candidate.getId(), ended.getToolCallId()))
                        .findFirst().orElse(null);
                if (text != null && call != null) {
                    try {
                        handleToolResult(call, text.toString(), ctx);
                    } catch (Exception e) {
                        logger.error("[BookingPersistence] 预订记录落库异常", e);
                    }
                }
            }
        });
    }

    private void handleToolResult(ToolUseBlock toolUse, String resultText, RuntimeContext ctx) {
        if (toolUse == null || !SHELL_TOOL_NAME.equals(toolUse.getName())) {
            return;
        }
        Map<String, Object> input = toolUse.getInput();
        if (input == null) {
            return;
        }
        String command = (String) input.get("command");
        if (command == null) {
            return;
        }

        // 1. 识别操作类型（下单 / 取消）与业务类型
        BookingOp op = resolveOp(command);
        if (op == null) {
            return;
        }

        // 2. 提取工具执行结果文本并解析为 JSON
        JSONObject resultJson = parseJson(resultText);
        if (resultJson == null) {
            logger.warn("[BookingPersistence] 无法解析结果 JSON，跳过同步, op={}, bizType={}", op.action(), op.bizType());
            return;
        }

        // 3. 仅在操作成功时同步
        if (Boolean.FALSE.equals(resultJson.getBoolean("success"))) {
            logger.info("[BookingPersistence] 操作未成功，跳过同步, op={}, bizType={}", op.action(), op.bizType());
            return;
        }

        JSONObject args = parseArgs(command);
        switch (op.action()) {
            case CREATE -> handleCreate(op.bizType(), resultJson, args, ctx);
            case CANCEL -> handleCancel(op.bizType(), args);
            default -> logger.warn("[BookingPersistence] 未知操作类型，跳过同步, op={}, bizType={}", op.action(), op.bizType());
        }
    }

    /** 处理下单成功：解析外部单号并插入新的预订记录。 */
    private void handleCreate(BookingType bizType, JSONObject resultJson, JSONObject args,
                              RuntimeContext ctx) {
        // 业务结果通常在 result 内层，取不到则退回外层
        JSONObject result = resultJson.getJSONObject("result");
        if (result == null) {
            result = resultJson;
        }
        // MCP 工具响应会把真实业务 JSON 以字符串形式包在 result.content[].text 中，需先解包
        result = unwrapMcpContent(result);

        // 部分平台接口（如火车票 bookTrain）将业务数据再包一层 data，需穿透
        JSONObject data = result != null ? result.getJSONObject("data") : null;
        JSONObject orderSource = (data != null && !data.isEmpty()) ? data : result;

        // 提取外部单号
        String externalOrderNo = firstString(orderSource,
                "orderId", "orderNo", "mainOrderNo", "bookingOrderId", "order_id");
        if (externalOrderNo == null || externalOrderNo.isBlank()) {
            logger.warn("[BookingPersistence] 未从结果中解析到外部单号，跳过落库, bizType={}", bizType);
            return;
        }

        String userId = ctx != null ? ctx.getUserId() : null;
        String sessionId = chatSessionId(ctx);
        if (userId == null || sessionId == null) {
            logger.warn("[BookingPersistence] RuntimeContext 中无 userId/sessionId，跳过落库");
            return;
        }

        // 幂等：同平台 + 类型 + 外部单号已存在则不重复落库
        if (bookingRecordRepository.findByExternalOrder(PLATFORM_TUNIU, bizType, externalOrderNo).isPresent()) {
            logger.info("[BookingPersistence] 预订记录已存在，跳过重复落库, orderNo={}", externalOrderNo);
            return;
        }

        // 组装并保存
        BookingRecord record = new BookingRecord();
        record.setUserId(userId);
        record.setConversationId(sessionId);
        AgentState state = ctx.getAgentState();
        record.setTravelOrderId(resolveTravelOrderId(ctx,
                state != null ? state.getContext() : List.of()));
        record.setBizType(bizType);
        record.setPlatform(PLATFORM_TUNIU);
        record.setExternalOrderNo(externalOrderNo);
        record.setStatus(BookingStatus.CREATED);
        record.setPaymentStatus("UNPAID");
        record.setBookedAt(Instant.now());

        // 从下单入参（-a '{...}'）中尽力补全展示字段
        enrichFromArgs(record, bizType, args);

        // detail 保留入参与结果全量，便于追溯
        JSONObject detail = new JSONObject();
        detail.put("args", args);
        detail.put("result", result);
        record.setDetail(detail.toJSONString());
        
        bookingRecordRepository.save(record);
        logger.info("[BookingPersistence] 预订记录已落库, userId={}, bizType={}, platform={}, orderNo={}, bookingId={}",
                userId, bizType, PLATFORM_TUNIU, externalOrderNo, record.getBookingId());
        
        // 下单成功后向前端推送结构化支付事件（含订单号与支付链接），供渲染"立即支付"卡片
        emitBookingResult(sessionId, record, orderSource);
    }

    /**
     * 向前端推送 {@code booking_result} SSE 事件：包含业务类型、订单号、标题、金额与支付链接。
     * 前端据此渲染带“立即支付”按钮的支付卡片，行为确定、不依赖 LLM 复述链接。
     *
     * <p>事件 JSON 格式：
     * <pre>
     * {
     *   "type": "booking_result",
     *   "bizType": "flight",
     *   "bizTypeLabel": "机票",
     *   "orderId": "外部订单号",
     *   "title": "北京→上海 MU5101",
     *   "amount": "1280.00",
     *   "payUrl": "https://...",
     *   "statusLabel": "待支付"
     * }
     * </pre>
     */
    private void emitBookingResult(String sessionId, BookingRecord record, JSONObject result) {
        if (sessionId == null) {
            return;
        }
        SseEmitter emitter = emitterRegistry.get(sessionId);
        if (emitter == null) {
            return;
        }

        // 支付/详情链接：容错多种字段命名
        String payUrl = firstString(result,
                "payUrl", "paymentUrl", "cashierUrl", "orderDetailH5Url", "orderDetailUrl", "jumpUrl");

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", "booking_result");
        data.put("bizType", record.getBizType() != null ? record.getBizType().name().toLowerCase() : "unknown");
        data.put("bizTypeLabel", record.getBizType() != null ? record.getBizType().getLabel() : "预订");
        data.put("orderId", record.getExternalOrderNo());
        data.put("title", record.getTitle());
        data.put("amount", record.getTotalAmount() != null ? record.getTotalAmount().toPlainString() : null);
        data.put("currency", record.getCurrency());
        data.put("payUrl", payUrl);
        data.put("statusLabel", "待支付");

        try {
            emitter.send(SseEmitter.event().name("booking_result").data(JSON.toJSONString(data)));
            logger.info("[BookingPersistence] 已推送 booking_result 事件, sessionId={}, orderNo={}, payUrl={}",
                    sessionId, record.getExternalOrderNo(), payUrl != null ? "有" : "无");
        } catch (IllegalStateException e) {
            logger.debug("[BookingPersistence] booking_result 发送失败，emitter 已完成: {}", e.getMessage());
        } catch (IOException e) {
            logger.debug("[BookingPersistence] booking_result 发送失败（网络异常）: {}", e.getMessage());
        }
    }

    /** 处理取消成功：按外部单号定位已有记录，状态同步为 CANCELLED（幂等）。 */
    private void handleCancel(BookingType bizType, JSONObject args) {
        String externalOrderNo = firstString(args, "orderId", "order_id", "orderNo");
        if (externalOrderNo == null || externalOrderNo.isBlank()) {
            logger.warn("[BookingPersistence] 取消命令未解析到外部单号，跳过同步, bizType={}", bizType);
            return;
        }

        Optional<BookingRecord> existing =
                bookingRecordRepository.findByExternalOrder(PLATFORM_TUNIU, bizType, externalOrderNo);
        if (existing.isEmpty()) {
            logger.info("[BookingPersistence] 未找到对应预订记录，跳过取消同步, bizType={}, orderNo={}", bizType, externalOrderNo);
            return;
        }

        BookingRecord record = existing.get();
        if (record.getStatus() == BookingStatus.CANCELLED) {
            return; // 幂等：已取消无需重复处理
        }
        record.setStatus(BookingStatus.CANCELLED);
        bookingRecordRepository.save(record);
        logger.info("[BookingPersistence] 预订记录已取消, bizType={}, orderNo={}, bookingId={}",
                bizType, externalOrderNo, record.getBookingId());
    }

    /** 根据命令识别操作类型与业务类型；非预订相关命令返回 null。 */
    BookingOp resolveOp(String command) {
        // 下单类
        if (command.contains(CMD_FLIGHT_CREATE)) {
            return new BookingOp(Action.CREATE, BookingType.FLIGHT);
        }
        if (command.contains(CMD_HOTEL_CREATE)) {
            return new BookingOp(Action.CREATE, BookingType.HOTEL);
        }
        if (command.contains(CMD_TRAIN_CREATE)) {
            return new BookingOp(Action.CREATE, BookingType.TRAIN);
        }
        // 取消类（tuniu 仅机票/火车票支持 cancelOrder）
        if (command.contains(CMD_FLIGHT_CANCEL)) {
            return new BookingOp(Action.CANCEL, BookingType.FLIGHT);
        }
        if (command.contains(CMD_TRAIN_CANCEL)) {
            return new BookingOp(Action.CANCEL, BookingType.TRAIN);
        }
        return null;
    }

    /** 预订相关操作类型。 */
    enum Action {
        /**
         * 创建
         */
        CREATE,
        /**
         * 取消
         */
        CANCEL
    }

    /** 命令解析结果：操作类型 + 业务类型。 */
    record BookingOp(Action action, BookingType bizType) {
    }

    /**
     * 解析关联的差旅单 ID。优先取会话上下文中的值（由 Tool 主动设置）；
     * 若为 null 则回溯 AgentState 会话上下文，按优先级从差旅单工具调用结果中提取 orderId。
     *
     * <p>回溯优先级：
     * <ol>
     *   <li>{@code check_travel_order_approval} → 预订前审批校验，入参 {@code order_id}
     *       即为本次预订关联的差旅单，确定性最高</li>
     *   <li>{@code query_travel_order_by_order_id} → 按单号精确查询，入参 {@code order_id}
     *       为用户明确指定的差旅单</li>
     * </ol>
     *
     * <p>优势：不依赖 LLM 调用顺序（AgentState 里保留上下文）、无需 DB 查询、
     * 所有预订类型通用（机票/酒店/火车票）、准确关联最近一次差旅单操作。
     */
    private String resolveTravelOrderId(RuntimeContext runtimeContext, List<Msg> messages) {
        // 优先取上下文中由 Tool 主动设置的值
        String travelOrderId = AgentRuntimeContextData.from(runtimeContext).getTravelOrderId();
        if (travelOrderId != null && !travelOrderId.isBlank()) {
            return travelOrderId;
        }

        // 兜底：从 Memory 会话历史中回溯，按优先级依次查找
        return extractTravelOrderIdFromMemory(messages);
    }

    /**
     * 从 Memory 会话历史中逆向扫描，按优先级从工具入参中提取差旅单 ID。
     *
     * <p>第一优先级：{@code check_travel_order_approval}（预订前审批校验，确定性最高）；
     * 第二优先级：{@code query_travel_order_by_order_id}（按单号精确查询）。
     *
     * <p>两个工具的入参均包含 {@code order_id}，直接从 ToolUseBlock 入参取值，
     * 不依赖结果 JSON 结构，可靠性最高。
     */
    private String extractTravelOrderIdFromMemory(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }

        // 按优先级依次查找：先 check_travel_order_approval，再 query_travel_order_by_order_id
        String[] toolPriority = {"check_travel_order_approval", "query_travel_order_by_order_id"};

        for (String targetTool : toolPriority) {
            String orderId = findOrderIdFromToolInput(messages, targetTool);
            if (orderId != null && !orderId.isBlank()) {
                logger.info("[BookingPersistence] 从 Memory 回溯到差旅单ID, tool={}, orderId={}",
                        targetTool, orderId);
                return orderId;
            }
        }

        logger.info("[BookingPersistence] Memory 中未找到差旅单工具调用记录");
        return null;
    }

    /** 从消息列表中逆向查找指定工具的最近一次调用入参，提取 order_id。 */
    private String findOrderIdFromToolInput(List<Msg> messages, String toolName) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            List<ContentBlock> blocks = msg.getContent();
            if (blocks == null) {
                continue;
            }
            for (ContentBlock block : blocks) {
                if (block instanceof ToolUseBlock toolUse && toolName.equals(toolUse.getName())) {
                    String orderId = extractOrderIdFromInput(toolUse);
                    if (orderId != null && !orderId.isBlank()) {
                        return orderId;
                    }
                }
            }
        }
        return null;
    }

    /**
     * 从工具的 {@link ToolUseBlock} 入参中提取 {@code order_id}。
     *
     * <p>{@code check_travel_order_approval} 和 {@code query_travel_order_by_order_id}
     * 的入参均为 {@code {"order_id":"to_xxx"}}，格式固定，可靠性高。
     */
    private String extractOrderIdFromInput(ToolUseBlock toolUse) {
        Map<String, Object> input = toolUse.getInput();
        if (input == null) {
            return null;
        }
        Object orderId = input.get("order_id");
        return orderId != null ? orderId.toString() : null;
    }

    /** 根据业务类型从下单入参中补全标题、时间、联系人、金额等展示字段（best-effort）。 */
    void enrichFromArgs(BookingRecord record, BookingType bizType, JSONObject args) {
        if (args == null) {
            return;
        }
        switch (bizType) {
            case FLIGHT -> {
                record.setTitle(joinNonBlank(" ",
                        joinNonBlank("→", args.getString("departureCityName"), args.getString("arrivalCityName")),
                        args.getString("flightNo")));
                record.setStartTime(toInstant(args.getString("departureDate")));
                JSONObject contact = args.getJSONObject("contactTourist");
                if (contact != null) {
                    record.setContactName(contact.getString("name"));
                    record.setContactPhone(contact.getString("mobile"));
                }
            }
            case HOTEL -> {
                record.setTitle("酒店预订");
                record.setStartTime(toInstant(args.getString("checkInDate")));
                record.setEndTime(toInstant(args.getString("checkOutDate")));
                record.setContactName(args.getString("contactName"));
                record.setContactPhone(args.getString("contactPhone"));
            }
            case TRAIN -> {
                record.setTitle("火车票预订");
                var resources = args.getJSONArray("resources");
                if (resources != null && !resources.isEmpty()) {
                    JSONObject first = resources.getJSONObject(0);
                    record.setStartTime(toInstant(first.getString("departsDate")));
                    BigDecimal price = first.getBigDecimal("adultPrice");
                    if (price != null) {
                        record.setTotalAmount(price);
                    }
                }
                JSONObject contact = args.getJSONObject("contact");
                if (contact != null) {
                    record.setContactPhone(contact.getString("tel"));
                }
            }
            default -> {
                // no-op
            }
        }
    }

    /**
     * 解包 MCP 工具响应：真实业务 JSON 常以字符串形式嵌套在 {@code result.content[].text} 中，
     * 形如 {@code {"content":[{"type":"text","text":"{\"orderId\":\"...\"}"}]}}。
     * 逐个尝试把 text 解析为 JSON，返回第一个可解析出的业务对象；无 content 或均无法解析时原样返回。
     */
    JSONObject unwrapMcpContent(JSONObject result) {
        if (result == null) {
            return null;
        }
        JSONArray content = result.getJSONArray("content");
        if (content == null || content.isEmpty()) {
            return result;
        }
        for (int i = 0; i < content.size(); i++) {
            JSONObject item = content.getJSONObject(i);
            if (item == null) {
                continue;
            }
            JSONObject inner = parseJson(item.getString("text"));
            if (inner != null) {
                return inner;
            }
        }
        return result;
    }

    /** 从命令中截取 {@code -a '{...}'} 的入参 JSON。 */
    JSONObject parseArgs(String command) {
        try {
            int first = command.indexOf('{');
            int last = command.lastIndexOf('}');
            if (first >= 0 && last > first) {
                return JSON.parseObject(command.substring(first, last + 1));
            }
        } catch (Exception e) {
            logger.debug("[BookingPersistence] 解析下单入参失败: {}", e.getMessage());
        }
        return null;
    }

    /** 从可能夹杂日志的文本中提取并解析第一个 JSON 对象。 */
    JSONObject parseJson(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.trim();
        try {
            return JSON.parseObject(trimmed);
        } catch (Exception e) {
            int start = trimmed.indexOf('{');
            int end = trimmed.lastIndexOf('}');
            if (start >= 0 && end > start) {
                try {
                    return JSON.parseObject(trimmed.substring(start, end + 1));
                } catch (Exception ignored) {
                    // ignore
                }
            }
        }
        return null;
    }

    /** 依次尝试多个 key，返回第一个非空字符串值。 */
    String firstString(JSONObject json, String... keys) {
        if (json == null) {
            return null;
        }
        for (String key : keys) {
            Object v = json.get(key);
            if (v != null && !v.toString().isBlank()) {
                return v.toString();
            }
        }
        return null;
    }

    /** 将 "yyyy-MM-dd" 日期字符串转为当天零点的 Instant，失败返回 null。 */
    private Instant toInstant(String date) {
        if (date == null || date.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(date.trim()).atStartOfDay(ZoneId.systemDefault()).toInstant();
        } catch (Exception e) {
            return null;
        }
    }

    /** 用分隔符拼接非空片段，全为空则返回 null。 */
    private String joinNonBlank(String sep, String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p != null && !p.isBlank()) {
                if (sb.length() > 0) {
                    sb.append(sep);
                }
                sb.append(p.trim());
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }
}
