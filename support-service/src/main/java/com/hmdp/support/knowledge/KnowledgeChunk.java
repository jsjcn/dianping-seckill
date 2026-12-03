package com.hmdp.support.knowledge;

public record KnowledgeChunk(String id, String documentId, int ordinal, int startChar, int endChar,
                             String text, float[] vector, String embeddingIdentity) {}
