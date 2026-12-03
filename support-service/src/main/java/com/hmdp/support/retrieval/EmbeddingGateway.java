package com.hmdp.support.retrieval;

import java.util.List;

public interface EmbeddingGateway {
    enum InputType { QUERY, DOCUMENT }
    record Embeddings(String identity, List<float[]> vectors) {}
    record Chunk(int index, int startChar, int endChar, String text) {}
    record Ranked(int index, double score, boolean truncated) {}
    Embeddings embed(List<String> texts, InputType type);
    List<Chunk> chunks(String text);
    List<Ranked> rerank(String query, List<String> passages);
}
