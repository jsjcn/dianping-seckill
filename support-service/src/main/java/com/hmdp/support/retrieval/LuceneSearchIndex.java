package com.hmdp.support.retrieval;

import com.hmdp.support.common.SupportException;
import com.hmdp.support.knowledge.*;
import jakarta.annotation.PreDestroy;
import org.apache.lucene.analysis.cn.smart.SmartChineseAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.*;
import org.apache.lucene.store.*;
import org.apache.lucene.util.BytesRef;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

@Component
public class LuceneSearchIndex implements SearchIndex, AutoCloseable {
    private final Directory directory;
    private final SmartChineseAnalyzer analyzer = new SmartChineseAnalyzer();
    private final IndexWriter writer;
    private final SearcherManager readers;
    public LuceneSearchIndex(@Value("${support.index-path}") String path) throws IOException {
        Files.createDirectories(Path.of(path));
        directory = FSDirectory.open(Path.of(path));
        writer = new IndexWriter(directory, new IndexWriterConfig(analyzer));
        readers = new SearcherManager(writer, new SearcherFactory());
    }
    @Override public synchronized void replace(KnowledgeDocument source, List<KnowledgeChunk> chunks) {
        try {
            List<Document> docs = new ArrayList<>();
            for (var chunk : chunks) {
                if (!chunk.documentId().equals(source.id())) throw new IllegalArgumentException("Wrong parent");
                var doc = new Document();
                doc.add(new StringField("chunk_id", chunk.id(), Field.Store.YES));
                doc.add(new StringField("parent_id", source.id(), Field.Store.YES));
                doc.add(new StringField("embedding_identity", chunk.embeddingIdentity(), Field.Store.NO));
                doc.add(new TextField("text", source.title() + "\n" + chunk.text(), Field.Store.NO));
                doc.add(new StoredField("passage", chunk.text()));
                doc.add(new KnnFloatVectorField("vector", chunk.vector(), VectorSimilarityFunction.DOT_PRODUCT));
                docs.add(doc);
            }
            writer.updateDocuments(new Term("parent_id", source.id()), docs);
            writer.commit();
            readers.maybeRefreshBlocking();
        } catch (IOException error) { throw unavailable(); }
    }
    @Override public synchronized void remove(String id) {
        try { writer.deleteDocuments(new Term("parent_id", id)); writer.commit(); readers.maybeRefreshBlocking(); }
        catch (IOException error) { throw unavailable(); }
    }
    @Override public List<Hit> search(String query, float[] vector, String identity, Set<String> allowed, int limit) {
        if (allowed.isEmpty()) return List.of();
        if (limit < 1 || limit > 50 || query.length() > 2000) throw new IllegalArgumentException("Search bounds exceeded");
        IndexSearcher searcher = null;
        try {
            searcher = readers.acquire();
            Query scopeFilter = new TermInSetQuery("parent_id", allowed.stream().map(BytesRef::new).toList());
            Query filter = scopeFilter;
            if (vector != null) {
                filter = new BooleanQuery.Builder().add(scopeFilter, BooleanClause.Occur.FILTER)
                    .add(new TermQuery(new Term("embedding_identity", identity)), BooleanClause.Occur.FILTER).build();
                if (searcher.count(scopeFilter) != searcher.count(filter))
                    throw SupportException.unavailable("INDEX_MODEL_MISMATCH", "模型版本已变化，知识索引需要重建");
            }
            Query lexical = new QueryParser("text", analyzer).parse(QueryParser.escape(query));
            Query filteredLexical = new BooleanQuery.Builder().add(lexical, BooleanClause.Occur.MUST)
                .add(filter, BooleanClause.Occur.FILTER).build();
            var lexicalHits = searcher.search(filteredLexical, limit).scoreDocs;
            var vectorHits = vector == null ? new ScoreDoc[0] : searcher.search(new KnnFloatVectorQuery("vector", vector, limit, filter), limit).scoreDocs;
            Map<String, MutableHit> fused = new HashMap<>();
            collect(searcher, lexicalHits, true, fused);
            collect(searcher, vectorHits, false, fused);
            return fused.values().stream().map(MutableHit::result)
                .sorted(Comparator.comparingDouble(Hit::fusionScore).reversed().thenComparing(Hit::chunkId)).limit(limit).toList();
        } catch (org.apache.lucene.queryparser.classic.ParseException error) { throw new IllegalArgumentException("Invalid search text"); }
        catch (IOException error) { throw unavailable(); }
        finally { if (searcher != null) try { readers.release(searcher); } catch (IOException ignored) { /* No payload logging. */ } }
    }
    private static void collect(IndexSearcher searcher, ScoreDoc[] scores, boolean lexical, Map<String, MutableHit> result) throws IOException {
        int rank = 0;
        var stored = searcher.storedFields();
        for (var score : scores) {
            rank++;
            Document doc = stored.document(score.doc);
            MutableHit hit = result.computeIfAbsent(doc.get("chunk_id"), key -> new MutableHit(key, doc.get("parent_id"), doc.get("passage")));
            if (lexical) hit.lexical = rank; else hit.vector = rank;
        }
    }
    private static class MutableHit {
        final String id, parent, text; int lexical, vector;
        MutableHit(String id, String parent, String text) { this.id=id; this.parent=parent; this.text=text; }
        Hit result() { return new Hit(id,parent,text,lexical,vector,(lexical==0 ? 0 : 1.0/(60+lexical)) + (vector==0 ? 0 : 1.0/(60+vector))); }
    }
    private static SupportException unavailable() { return SupportException.unavailable("SEARCH_UNAVAILABLE", "知识索引暂时不可用"); }
    @PreDestroy @Override public void close() throws IOException { readers.close(); writer.close(); directory.close(); analyzer.close(); }
}
