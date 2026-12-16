package com.gogo.travel.agent.middleware;

import com.gogo.travel.apikey.service.ApiKeyService;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.message.ToolUseBlock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Shell 命令 API Key 注入抽象基类。
 *
 * <p>在 acting middleware 阶段检测 {@code execute_shell_command} 工具调用
 * 且命令命中子类定义的特征时，从 {@link ApiKeyService} 读取当前用户的 API Key，
 * 由子类决定如何注入到命令中。</p>
 *
 * <p>子类只需实现 4 个抽象方法：
 * <ul>
 *   <li>{@link #providerName()} - ApiKeyService 中注册的 provider 名</li>
 *   <li>{@link #logTag()} - 日志前缀，便于排查</li>
 *   <li>{@link #shouldHandle(String)} - 该命令是否需要本 middleware 处理（含防重复注入）</li>
 *   <li>{@link #transformCommand(String, String)} - 注入 API Key 后的新命令</li>
 * </ul>
 *
 * @author Hollis
 */
public abstract class AbstractShellApiKeyMiddleware implements MiddlewareBase {

    /** 需要拦截的 Shell 工具名 */
    protected static final String SHELL_TOOL_NAME = "execute_shell_command";

    /** 子类自报的 logger，自动绑定到具体子类 */
    protected final Logger logger = LoggerFactory.getLogger(getClass());

    @Autowired
    protected ApiKeyService apiKeyService;

    @Override
    public int order() {
        // Inner order relative to command isolation middleware.
        return 96;
    }

    @Override
    public final Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                          Function<ActingInput, Flux<AgentEvent>> next) {
        List<ToolUseBlock> calls = input.toolCalls();
        if (calls == null || calls.isEmpty()) {
            return next.apply(input);
        }
        return Flux.fromIterable(calls)
                .concatMap(call -> transform(call, ctx))
                .collectList()
                .flatMapMany(transformed -> next.apply(new ActingInput(transformed)));
    }

    /**
     * 统一处理流程：解析 command → shouldHandle 判断 → 读取 API Key → 转换 ToolUseBlock。
     */
    protected Mono<ToolUseBlock> transform(ToolUseBlock toolUse, RuntimeContext ctx) {
        if (toolUse == null || !SHELL_TOOL_NAME.equals(toolUse.getName())) {
            return Mono.just(toolUse);
        }

        Map<String, Object> input = toolUse.getInput();
        if (input == null) {
            return Mono.just(toolUse);
        }

        String command = (String) input.get("command");
        if (command == null || !shouldHandle(command)) {
            return Mono.just(toolUse);
        }

        return Mono.defer(() -> {
            String userId = ctx != null ? ctx.getUserId() : null;
            if (userId == null || userId.isBlank()) {
                logger.warn("[{}] RuntimeContext 中无 userId，跳过 API Key 注入", logTag());
                return Mono.just(toolUse);
            }

            logger.debug("[{}] 尝试注入 API Key, command={}, userId={}", logTag(), command, userId);

            String apiKey = apiKeyService.getApiKey(userId, providerName());
            if (apiKey == null) {
                logger.warn("[{}] 用户未配置 API Key, userId={}", logTag(), userId);
                return Mono.just(toolUse);
            }

            String newCommand = transformCommand(command, apiKey);
            // transformCommand 返回原命令或 null 视为无效，跳过注入
            if (newCommand == null || newCommand.equals(command)) {
                return Mono.just(toolUse);
            }

            Map<String, Object> newInput = new HashMap<>(input);
            newInput.put("command", newCommand);

            ToolUseBlock newToolUse = new ToolUseBlock(
                    toolUse.getId(),
                    toolUse.getName(),
                    newInput,
                    toolUse.getContent(),
                    toolUse.getMetadata());

            logger.info("[{}] 已注入 API Key, userId={}", logTag(), userId);
            return Mono.just(newToolUse);
        });
    }

    /** ApiKeyService 中注册的 provider 名称 */
    protected abstract String providerName();

    /** 日志标签，便于排查（例如 "FlightApiKey" / "TuniuApiKey"） */
    protected abstract String logTag();

    /**
     * 判断命令是否需要本 middleware 处理。
     *
     * <p>子类应在此方法内实现特征匹配与防重复注入逻辑。</p>
     */
    protected abstract boolean shouldHandle(String command);

    /**
     * 注入 API Key 后的新命令。
     *
     * @return 注入后的命令；返回 null 或原 command 表示不注入
     */
    protected abstract String transformCommand(String command, String apiKey);
}
