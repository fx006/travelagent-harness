package com.gogo.travel.agent.knowledge;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/** AgentScope tools that expose application-owned knowledge retrieval to agents. */
public final class KnowledgeSearchTools {

    private static final Logger logger = LoggerFactory.getLogger(KnowledgeSearchTools.class);
    private static final double POLICY_SCORE_THRESHOLD = 0.5;

    private final ApplicationVectorIndex policy;
    private final ApplicationVectorIndex guidelines;
    private final BailianIndexClient attractions;

    public KnowledgeSearchTools(ApplicationVectorIndex policy, ApplicationVectorIndex guidelines,
                                BailianIndexClient attractions) {
        this.policy = policy;
        this.guidelines = guidelines;
        this.attractions = attractions;
    }

    @Tool(name = "search_travel_knowledge", description = "检索公司通用差旅管理制度与差旅注意事项。用户询问通用制度、报销流程、出差注意事项时调用。返回内容仅作参考。")
    public Mono<String> searchTravelKnowledge(
            @ToolParam(name = "query", description = "需要检索的差旅制度或注意事项问题") String query) {
        return Mono.fromCallable(() -> {
            List<ApplicationVectorIndex.ScoredDocument> hits = new ArrayList<>();
            hits.addAll(policy.search(query, 5));
            hits.addAll(guidelines.search(query, 5));
            return hits.stream().filter(hit -> hit.score() >= POLICY_SCORE_THRESHOLD)
                    .sorted((left, right) -> Double.compare(right.score(), left.score()))
                    .limit(5)
                    .map(hit -> "[" + hit.metadata().getOrDefault("source", "差旅资料") + "] " + hit.text())
                    .reduce((left, right) -> left + "\n\n" + right)
                    .orElse("暂未收录该政策或注意事项。");
        }).doOnError(error -> logger.error("差旅知识检索失败", error))
                .onErrorResume(error -> Mono.just("差旅知识库暂时无法检索，请稍后重试。"));
    }

    @Tool(name = "search_attraction_knowledge", description = "检索目的地景点知识库。用户询问目的地景点、游览建议或景点介绍时调用。")
    public Mono<String> searchAttractions(
            @ToolParam(name = "query", description = "目的地与景点相关问题") String query) {
        return attractions.search(query, 5)
                .map(hits -> hits.stream().filter(hit -> hit.score() >= POLICY_SCORE_THRESHOLD)
                        .map(BailianIndexClient.KnowledgeHit::text)
                        .reduce((left, right) -> left + "\n\n" + right)
                        .orElse("暂未检索到相关景点资料。"))
                .doOnError(error -> logger.error("景点知识检索失败", error))
                .onErrorResume(error -> Mono.just("景点知识库暂时无法检索，请稍后重试。"));
    }
}
