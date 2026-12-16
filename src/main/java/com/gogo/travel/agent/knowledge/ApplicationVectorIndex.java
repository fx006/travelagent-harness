package com.gogo.travel.agent.knowledge;

import io.agentscope.core.embedding.EmbeddingModel;
import io.agentscope.core.message.TextBlock;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Small application-owned in-memory vector index for compact, startup-loaded corpora. */
public class ApplicationVectorIndex {

    private final EmbeddingModel embeddingModel;
    private final List<VectorDocument> documents = new ArrayList<>();

    public ApplicationVectorIndex(EmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    public synchronized void add(String text, Map<String, Object> metadata) {
        if (text == null || text.isBlank()) return;
        double[] vector = embeddingModel.embed(TextBlock.builder().text(text).build()).block();
        if (vector == null || vector.length == 0) {
            throw new IllegalStateException("Embedding model returned an empty vector");
        }
        documents.add(new VectorDocument(text, Map.copyOf(metadata), vector));
    }

    public synchronized int size() {
        return documents.size();
    }

    public List<ScoredDocument> search(String query, int limit) {
        if (query == null || query.isBlank() || limit < 1) return List.of();
        double[] queryVector = embeddingModel.embed(TextBlock.builder().text(query).build()).block();
        if (queryVector == null || queryVector.length == 0) {
            throw new IllegalStateException("Embedding model returned an empty query vector");
        }
        synchronized (this) {
            return documents.stream()
                    .map(document -> new ScoredDocument(document.text(), document.metadata(), cosine(queryVector, document.vector())))
                    .sorted(Comparator.comparingDouble(ScoredDocument::score).reversed())
                    .limit(limit)
                    .toList();
        }
    }

    private static double cosine(double[] left, double[] right) {
        if (left.length != right.length) throw new IllegalArgumentException("Embedding dimensions do not match");
        double dot = 0, leftNorm = 0, rightNorm = 0;
        for (int i = 0; i < left.length; i++) {
            dot += left[i] * right[i];
            leftNorm += left[i] * left[i];
            rightNorm += right[i] * right[i];
        }
        return leftNorm == 0 || rightNorm == 0 ? 0 : dot / Math.sqrt(leftNorm * rightNorm);
    }

    private record VectorDocument(String text, Map<String, Object> metadata, double[] vector) {}

    public record ScoredDocument(String text, Map<String, Object> metadata, double score) {}
}
