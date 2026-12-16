package com.gogo.travel.agent.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Thin application-owned adapter for Bailian's document retrieval HTTP API. */
public final class BailianIndexClient {

    private final String workspaceId;
    private final String indexId;
    private final String apiKey;
    private final WebClient webClient;
    public BailianIndexClient(String workspaceId, String indexId, String apiKey) {
        this.workspaceId = workspaceId;
        this.indexId = indexId;
        this.apiKey = apiKey;
        String baseUrl = workspaceId == null || workspaceId.isBlank()
                ? "https://invalid.invalid" : "https://" + workspaceId + ".cn-beijing.maas.aliyuncs.com";
        this.webClient = WebClient.builder().baseUrl(baseUrl).build();
    }

    public Mono<List<KnowledgeHit>> search(String query, int topK) {
        if (workspaceId == null || workspaceId.isBlank() || indexId == null || indexId.isBlank()
                || apiKey == null || apiKey.isBlank()) {
            return Mono.error(new IllegalStateException("百炼景点知识库未配置 workspace-id、index-id 或 API Key"));
        }
        return webClient.post().uri("/api/v1/indices/rag/index/retrieve")
                .header("Authorization", "Bearer " + apiKey)
                .bodyValue(Map.of("index_id", indexId, "query", query, "top_k", topK))
                .retrieve().bodyToMono(JsonNode.class)
                .map(this::parseHits);
    }

    private List<KnowledgeHit> parseHits(JsonNode response) {
        JsonNode nodes = response.path("data").path("nodes");
        if (!nodes.isArray()) nodes = response.path("nodes");
        List<KnowledgeHit> hits = new ArrayList<>();
        for (JsonNode node : nodes) {
            String text = node.path("text").asText("");
            double score = node.path("score").asDouble(0);
            if (!text.isBlank()) hits.add(new KnowledgeHit(text, score));
        }
        return hits;
    }

    public record KnowledgeHit(String text, double score) {}
}
