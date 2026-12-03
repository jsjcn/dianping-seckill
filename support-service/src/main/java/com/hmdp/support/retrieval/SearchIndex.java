package com.hmdp.support.retrieval;

import com.hmdp.support.knowledge.KnowledgeChunk;
import com.hmdp.support.knowledge.KnowledgeDocument;
import java.util.List;
import java.util.Set;

public interface SearchIndex {
    record Hit(String chunkId, String documentId, String text, int lexicalRank, int vectorRank, double fusionScore) {}
    void replace(KnowledgeDocument document, List<KnowledgeChunk> chunks);
    void remove(String documentId);
    List<Hit> search(String query, float[] vector, String identity, Set<String> allowedDocumentIds, int limit);
}
