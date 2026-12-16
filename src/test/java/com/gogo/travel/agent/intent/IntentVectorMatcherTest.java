package com.gogo.travel.agent.intent;

import com.gogo.travel.agent.knowledge.ApplicationVectorIndex;
import io.agentscope.core.embedding.EmbeddingModel;
import io.agentscope.core.message.ContentBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("IntentVectorMatcher L2 阈值与歧义 margin 测试")
class IntentVectorMatcherTest {

    @Test
    @DisplayName("不同意图且分差小应放行到 L3")
    void shouldAbstainWhenTopTwoIntentsAreClose() {
        assertTrue(matcherOf(doc(IntentCategory.FLIGHT_SEARCH, "航班", .82),
                doc(IntentCategory.HOTEL_SEARCH, "酒店", .79)).match("query").isEmpty());
    }

    @Test
    @DisplayName("分差足够大应命中 top1")
    void shouldHitWhenMarginIsLargeEnough() {
        Optional<IntentRecognitionResult> result = matcherOf(doc(IntentCategory.FLIGHT_SEARCH, "航班", .90),
                doc(IntentCategory.HOTEL_SEARCH, "酒店", .76)).match("query");
        assertTrue(result.isPresent());
        assertEquals(IntentCategory.FLIGHT_SEARCH, result.get().getPrimary());
        assertEquals(IntentRecognitionResult.Confidence.HIGH, result.get().getIntents().get(0).getConfidence());
    }

    @Test
    @DisplayName("同意图样本分差小也应命中")
    void shouldHitWhenTopTwoShareSameIntent() {
        Optional<IntentRecognitionResult> result = matcherOf(doc(IntentCategory.POLICY_QUERY, "住宿要求", .80),
                doc(IntentCategory.POLICY_QUERY, "住宿上限", .79)).match("query");
        assertTrue(result.isPresent());
        assertEquals(IntentCategory.POLICY_QUERY, result.get().getPrimary());
    }

    @Test
    @DisplayName("低于阈值应放行到 L3")
    void shouldAbstainWhenBelowThreshold() {
        assertTrue(matcherOf(doc(IntentCategory.GENERAL_INFO, "天气", .60)).match("query").isEmpty());
    }

    @Test
    @DisplayName("单条结果按阈值正常命中")
    void shouldHitWithSingleDocument() {
        Optional<IntentRecognitionResult> result = matcherOf(doc(IntentCategory.REIMBURSEMENT, "报销", .88)).match("query");
        assertTrue(result.isPresent());
        assertEquals(IntentCategory.REIMBURSEMENT, result.get().getPrimary());
    }

    private static IntentVectorMatcher matcherOf(ApplicationVectorIndex.ScoredDocument... docs) {
        ApplicationVectorIndex index = new ApplicationVectorIndex(new EmbeddingModel() {
            @Override public Mono<double[]> embed(ContentBlock content) { return Mono.just(new double[]{1}); }
            @Override public String getModelName() { return "test"; }
            @Override public int getDimensions() { return 1; }
        }) {
            @Override public List<ScoredDocument> search(String query, int limit) {
                return List.of(docs).stream().limit(limit).toList();
            }
        };
        return new IntentVectorMatcher(index);
    }

    private static ApplicationVectorIndex.ScoredDocument doc(IntentCategory category, String text, double score) {
        return new ApplicationVectorIndex.ScoredDocument(text, Map.of("intent", category.getCode()), score);
    }
}
