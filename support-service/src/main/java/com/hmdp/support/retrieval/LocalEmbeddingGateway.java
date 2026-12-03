package com.hmdp.support.retrieval;

import com.hmdp.support.common.Json;
import com.hmdp.support.common.SupportException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@Component
public class LocalEmbeddingGateway implements EmbeddingGateway {
    public static final int DIMENSIONS = 512;
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(3)).build();
    private final URI base;
    private final String token;
    private final Json json;
    public LocalEmbeddingGateway(@Value("${support.embedding-url}") String url,
                                 @Value("${support.internal-token}") String token, Json json) {
        this.base = URI.create(url); this.token = token; this.json = json;
        if (!Set.of("http", "https").contains(base.getScheme())) throw new IllegalArgumentException("Invalid model service scheme");
    }
    @Override public Embeddings embed(List<String> texts, InputType type) {
        if (texts.isEmpty() || texts.size() > 32) throw new IllegalArgumentException("Invalid embedding batch");
        JsonNode response = post("/v1/embeddings", Map.of("input", texts, "input_type", type.name().toLowerCase(Locale.ROOT)));
        if (!response.path("model").asText().equals("BAAI/bge-small-zh-v1.5") || response.path("dimensions").asInt() != DIMENSIONS
            || !response.path("normalized").asBoolean() || response.path("data").size() != texts.size()) throw invalid();
        if (!response.path("revision").asText().matches("[a-f0-9]{40}")
            || !response.path("weights_sha256").asText().matches("[a-f0-9]{64}")
            || response.path("pipeline_version").asText().isBlank()) throw invalid();
        String identity = response.path("model").asText() + "@" + response.path("revision").asText()
            + ":" + response.path("pipeline_version").asText() + ":" + response.path("weights_sha256").asText();
        List<float[]> vectors = new ArrayList<>();
        for (int index = 0; index < texts.size(); index++) {
            var item = response.path("data").get(index);
            if (item.path("index").asInt(-1) != index || item.path("embedding").size() != DIMENSIONS) throw invalid();
            float[] vector = new float[DIMENSIONS]; double norm = 0;
            for (int i = 0; i < DIMENSIONS; i++) {
                if (!item.path("embedding").get(i).isNumber()) throw invalid();
                vector[i] = (float) item.path("embedding").get(i).asDouble();
                if (!Float.isFinite(vector[i])) throw invalid();
                norm += vector[i] * vector[i];
            }
            if (Math.abs(norm - 1) > 0.001) throw invalid();
            vectors.add(vector);
        }
        return new Embeddings(identity, List.copyOf(vectors));
    }
    @Override public List<Chunk> chunks(String text) {
        var response = post("/v1/chunks", Map.of("text", text, "token_limit", 300, "overlap", 48));
        List<Chunk> result = new ArrayList<>(); int index = 0;
        for (var chunk : response.path("chunks")) {
            int start = chunk.path("start_char").asInt(-1), end = chunk.path("end_char").asInt(-1);
            // Python offsets count Unicode code points, Java strings use UTF-16.
            int count = text.codePointCount(0, text.length());
            if (start < 0 || end <= start || end > count || chunk.path("index").asInt(-1) != index) throw invalid();
            int javaStart = text.offsetByCodePoints(0, start), javaEnd = text.offsetByCodePoints(0, end);
            String exact = text.substring(javaStart, javaEnd);
            if (!exact.equals(chunk.path("text").asText())) throw invalid();
            result.add(new Chunk(index++, javaStart, javaEnd, exact));
        }
        if (result.isEmpty()) throw invalid();
        int covered = 0;
        for (var chunk : result) { if (chunk.startChar() > covered) throw invalid(); covered = Math.max(covered, chunk.endChar()); }
        if (covered != text.length()) throw invalid();
        return List.copyOf(result);
    }
    @Override public List<Ranked> rerank(String query, List<String> passages) {
        var response = post("/v1/rerank", Map.of("query", query, "documents", passages));
        if (!response.path("model").asText().equals("BAAI/bge-reranker-base")) throw invalid();
        var results = new ArrayList<Ranked>(); var indexes = new HashSet<Integer>();
        for (var item : response.path("results")) {
            int index = item.path("index").asInt(-1); double score = item.path("score").asDouble(Double.NaN);
            if (index < 0 || index >= passages.size() || !indexes.add(index) || !Double.isFinite(score)) throw invalid();
            results.add(new Ranked(index, score, item.path("truncated").asBoolean()));
        }
        if (results.size() != passages.size()) throw invalid();
        return results.stream().sorted(Comparator.comparingDouble(Ranked::score).reversed()).toList();
    }
    private JsonNode post(String path, Object body) {
        if (token.length() < 24) throw SupportException.unavailable("MODEL_NOT_CONFIGURED", "本地检索模型尚未配置");
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json").header("X-Internal-Token", token)
            .POST(HttpRequest.BodyPublishers.ofString(json.write(body))).build();
        long deadline=System.nanoTime()+Duration.ofSeconds(20).toNanos();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                long remaining=deadline-System.nanoTime();
                if (remaining<=0) break;
                request=HttpRequest.newBuilder(request, (name,value) -> true)
                    .timeout(Duration.ofNanos(Math.min(remaining,Duration.ofSeconds(15).toNanos()))).build();
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return json.tree(response.body());
                if (response.statusCode() == 422) {
                    var detail=json.tree(response.body()).path("detail");
                    if (Set.of("INPUT_TOO_LONG","QUERY_TOO_LONG").contains(detail.path("code").asText()))
                        throw new SupportException("MODEL_INPUT_TOO_LONG", "检索文本超过模型限制，请缩短问题或分块", 422);
                    String type=detail.isArray() && !detail.isEmpty() ? detail.get(0).path("type").asText() : "unknown";
                    String location=detail.isArray() && !detail.isEmpty() ? detail.get(0).path("loc").toString() : "unknown";
                    // Only the validation error type is surfaced, never input text or credentials.
                    throw SupportException.unavailable("MODEL_PROTOCOL_MISMATCH", "Model request validation failed: " + type + " at " + location);
                }
                if (response.statusCode() != 429 && response.statusCode() < 500) throw invalid();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt(); throw SupportException.unavailable("MODEL_INTERRUPTED", "检索已中断");
            } catch (java.io.IOException ignored) { /* One bounded read-only retry. */ }
            if (attempt==0) try { Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextLong(50,151)); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw SupportException.unavailable("MODEL_INTERRUPTED","检索已中断"); }
        }
        throw SupportException.unavailable("MODEL_UNAVAILABLE", "检索模型暂时不可用");
    }
    private static SupportException invalid() { return SupportException.unavailable("INVALID_MODEL_RESPONSE", "检索模型返回了无效结果"); }
}
