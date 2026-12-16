package com.gogo.travel.config;

import com.gogo.travel.agent.intent.IntentCategory;
import com.gogo.travel.agent.intent.IntentVectorMatcher;
import com.gogo.travel.agent.knowledge.ApplicationVectorIndex;
import io.agentscope.core.embedding.EmbeddingModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import jakarta.annotation.PostConstruct;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Application-layer vector index for the L2 intent router. */
@Configuration
public class IntentRouterKnowledgeConfig {

    private static final Logger logger = LoggerFactory.getLogger(IntentRouterKnowledgeConfig.class);

    @Autowired
    private IntentSeedExamplesProperties seedExamplesProperties;

    private final Map<IntentCategory, List<String>> categoryExamples = new LinkedHashMap<>();

    @Bean("intentCategoryExamples")
    public Map<IntentCategory, List<String>> intentCategoryExamples() {
        return new LinkedHashMap<>(categoryExamples);
    }

    @Bean("intentRouterIndex")
    public ApplicationVectorIndex intentRouterIndex(EmbeddingModel travelKnowledgeEmbeddingModel) {
        if (categoryExamples.isEmpty()) initSeedExamples();
        ApplicationVectorIndex index = new ApplicationVectorIndex(travelKnowledgeEmbeddingModel);
        int sequence = 0;
        for (Map.Entry<IntentCategory, List<String>> entry : categoryExamples.entrySet()) {
            IntentCategory category = entry.getKey();
            for (String example : entry.getValue()) {
                index.add(example, Map.of("intent", category.getCode(),
                        "target_agent", category.getDefaultTargetAgent(), "sequence", sequence++));
            }
        }
        logger.info("[INTENT_ROUTER] 意图向量索引启动完成，预填充样本数={}", sequence);
        return index;
    }

    @Bean("intentVectorMatcher")
    public IntentVectorMatcher intentVectorMatcher(@Qualifier("intentRouterIndex") ApplicationVectorIndex index) {
        return new IntentVectorMatcher(index);
    }

    @PostConstruct
    void initSeedExamples() {
        categoryExamples.clear();
        Map<String, List<String>> seed = seedExamplesProperties.getSeedExamples();
        if (seed == null || seed.isEmpty()) {
            logger.warn("[INTENT_ROUTER] 未加载到意图种子语料，请检查 intent-seed.yml 是否被正确 import");
            return;
        }
        for (Map.Entry<String, List<String>> entry : seed.entrySet()) {
            categoryExamples.put(IntentCategory.fromCode(entry.getKey()), List.copyOf(entry.getValue()));
        }
    }
}
