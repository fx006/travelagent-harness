package com.gogo.travel.config;

import com.gogo.travel.agent.knowledge.ApplicationVectorIndex;
import com.gogo.travel.agent.knowledge.BailianIndexClient;
import com.gogo.travel.agent.knowledge.KnowledgeSearchTools;
import io.agentscope.core.embedding.dashscope.DashScopeTextEmbedding;
import io.agentscope.core.embedding.EmbeddingModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;

import java.io.InputStream;
import java.util.Map;

/** Application-layer knowledge retrieval wiring for AgentScope 2. */
@Configuration
public class KnowledgeSearchConfig {

    private static final Logger logger = LoggerFactory.getLogger(KnowledgeSearchConfig.class);
    private static final int EMBEDDING_DIMENSIONS = 1024;

    @Bean
    public EmbeddingModel travelKnowledgeEmbeddingModel(
            @Value("${agentscope.dashscope.api-key:${DASHSCOPE_API_KEY:}}") String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("差旅知识检索要求配置 agentscope.dashscope.api-key（或 DASHSCOPE_API_KEY）");
        }
        return DashScopeTextEmbedding.builder().modelName("text-embedding-v4")
                .dimensions(EMBEDDING_DIMENSIONS).apiKey(apiKey).build();
    }

    @Bean("corporateTravelPolicyIndex")
    public ApplicationVectorIndex corporateTravelPolicyIndex(EmbeddingModel travelKnowledgeEmbeddingModel,
            @Value("classpath:dataset/business_travel_policy.docx") Resource resource) {
        return loadDocxIndex(travelKnowledgeEmbeddingModel, resource, "dataset/business_travel_policy.docx", 400);
    }

    @Bean("corporateTravelGuidelinesIndex")
    public ApplicationVectorIndex corporateTravelGuidelinesIndex(EmbeddingModel travelKnowledgeEmbeddingModel,
            @Value("classpath:dataset/business_travel_guidelines.docx") Resource resource) {
        return loadDocxIndex(travelKnowledgeEmbeddingModel, resource, "dataset/business_travel_guidelines.docx", 500);
    }

    @Bean
    public BailianIndexClient attractionIndexClient(
            @Value("${agentscope.bailian.workspace-id:}") String workspaceId,
            @Value("${agentscope.bailian.index-id:}") String indexId,
            @Value("${agentscope.dashscope.api-key:${DASHSCOPE_API_KEY:}}") String apiKey) {
        return new BailianIndexClient(workspaceId, indexId, apiKey);
    }

    @Bean
    public KnowledgeSearchTools knowledgeSearchTools(
            @org.springframework.beans.factory.annotation.Qualifier("corporateTravelPolicyIndex") ApplicationVectorIndex policy,
            @org.springframework.beans.factory.annotation.Qualifier("corporateTravelGuidelinesIndex") ApplicationVectorIndex guidelines,
            BailianIndexClient attractionIndexClient) {
        return new KnowledgeSearchTools(policy, guidelines, attractionIndexClient);
    }

    private ApplicationVectorIndex loadDocxIndex(EmbeddingModel embedding, Resource resource, String label, int chunkSize) {
        ApplicationVectorIndex index = new ApplicationVectorIndex(embedding);
        try (InputStream input = resource.getInputStream()) {
            for (String chunk : DocxTextChunker.read(input, chunkSize)) {
                index.add(chunk, Map.of("source", label));
            }
        } catch (Exception e) {
            throw new IllegalStateException("读取并索引 [" + label + "] 失败，请确认语料文件存在且可解析。", e);
        }
        logger.info("[KNOWLEDGE] 已装载 {} 个切片：{}", index.size(), label);
        return index;
    }
}
