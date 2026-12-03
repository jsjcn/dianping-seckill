package com.hmdp.support.knowledge;

import com.hmdp.support.common.Json;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@Repository
public class KnowledgeRepository {
    private final JdbcTemplate jdbc;
    private final Json json;
    public KnowledgeRepository(JdbcTemplate jdbc, Json json) { this.jdbc = jdbc; this.json = json; }
    private static Instant instant(Timestamp value) { return value == null ? null : value.toInstant(); }
    private static final RowMapper<KnowledgeDocument> DOCUMENT = (rs, row) -> new KnowledgeDocument(
        rs.getString("id"), rs.getString("policy_key"), rs.getInt("version"), rs.getString("shop_id"),
        rs.getString("voucher_id"), rs.getString("topic"), rs.getString("title"), rs.getString("content"),
        rs.getString("rules_json"), instant(rs.getTimestamp("valid_from")), instant(rs.getTimestamp("valid_to")),
        KnowledgeDocument.Status.valueOf(rs.getString("status")), KnowledgeDocument.SourceKind.valueOf(rs.getString("source_kind")),
        rs.getString("source_uri"), rs.getString("author_id"), rs.getString("reviewer_id"), rs.getString("checksum"),
        rs.getLong("state_version"), instant(rs.getTimestamp("created_at")));

    public Optional<KnowledgeDocument> find(String id) {
        return jdbc.query("SELECT * FROM knowledge_document WHERE id=?", DOCUMENT, id).stream().findFirst();
    }
    public List<KnowledgeDocument> listScope(String shopId) {
        return jdbc.query("SELECT * FROM knowledge_document WHERE shop_id=? ORDER BY created_at DESC", DOCUMENT, shopId);
    }
    public void ensurePolicyLock(String key) {
        try { jdbc.update("INSERT INTO knowledge_policy_lock(policy_key) VALUES (?)", key); }
        catch (DuplicateKeyException exists) { /* Stable lock row already exists. */ }
    }
    public void lockPolicy(String key) {
        jdbc.queryForObject("SELECT policy_key FROM knowledge_policy_lock WHERE policy_key=? FOR UPDATE", String.class, key);
    }
    public int nextVersion(String key) {
        return Objects.requireNonNull(jdbc.queryForObject("SELECT COALESCE(MAX(version),0)+1 FROM knowledge_document WHERE policy_key=?", Integer.class, key));
    }
    public void insert(KnowledgeDocument doc) {
        jdbc.update("""
            INSERT INTO knowledge_document(id,policy_key,version,shop_id,voucher_id,topic,title,content,rules_json,
            valid_from,valid_to,status,source_kind,source_uri,author_id,reviewer_id,checksum,state_version,created_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, doc.id(), doc.policyKey(), doc.version(), doc.shopId(), doc.voucherId(), doc.topic(), doc.title(),
            doc.content(), doc.rulesJson(), Timestamp.from(doc.validFrom()), stamp(doc.validTo()), doc.status().name(),
            doc.sourceKind().name(), doc.sourceUri(), doc.authorId(), doc.reviewerId(), doc.checksum(), doc.stateVersion(), Timestamp.from(doc.createdAt()));
    }
    public int transition(String id, long expected, KnowledgeDocument.Status from, KnowledgeDocument.Status to, String reviewerId) {
        return jdbc.update("UPDATE knowledge_document SET status=?,reviewer_id=?,state_version=state_version+1 WHERE id=? AND state_version=? AND status=?",
            to.name(), reviewerId, id, expected, from.name());
    }
    public List<KnowledgeDocument> overlapping(KnowledgeDocument candidate) {
        return jdbc.query("SELECT * FROM knowledge_document WHERE policy_key=? AND status='PUBLISHED' AND id<>? "
            + "AND (valid_to IS NULL OR valid_to>?) AND (? IS NULL OR valid_from<?)", DOCUMENT,
            candidate.policyKey(), candidate.id(), stamp(candidate.validFrom()), stamp(candidate.validTo()), stamp(candidate.validTo()));
    }
    public void closeValidity(String id, Instant time) {
        jdbc.update("UPDATE knowledge_document SET valid_to=?,state_version=state_version+1 WHERE id=?", stamp(time), id);
    }
    public List<KnowledgeDocument> eligible(String shopId, String voucherId, Instant asOf) {
        return jdbc.query("""
            SELECT * FROM knowledge_document WHERE status='PUBLISHED'
            AND valid_from<=? AND (valid_to IS NULL OR valid_to>?)
            AND ((shop_id=? AND (voucher_id IS NULL OR voucher_id=?)) OR (shop_id='PLATFORM' AND voucher_id IS NULL))
            ORDER BY policy_key, version DESC
            """, DOCUMENT, stamp(asOf), stamp(asOf), shopId, voucherId);
    }
    public void insertChunks(List<KnowledgeChunk> chunks) {
        for (var chunk : chunks) jdbc.update("INSERT INTO knowledge_chunk VALUES (?,?,?,?,?,?,?,?)",
            chunk.id(), chunk.documentId(), chunk.ordinal(), chunk.startChar(), chunk.endChar(), chunk.text(),
            json.write(chunk.vector()), chunk.embeddingIdentity());
    }
    public List<KnowledgeChunk> chunks(String documentId) {
        return jdbc.query("SELECT * FROM knowledge_chunk WHERE document_id=? ORDER BY ordinal", (rs, row) -> new KnowledgeChunk(
            rs.getString("id"), rs.getString("document_id"), rs.getInt("ordinal"), rs.getInt("start_char"), rs.getInt("end_char"),
            rs.getString("text_content"), json.read(rs.getString("vector_json"), float[].class), rs.getString("embedding_identity")), documentId);
    }
    public void enqueueIndex(String id, Instant now) {
        int count = jdbc.update("UPDATE knowledge_index_event SET state='PENDING',last_error=NULL,updated_at=? WHERE document_id=?", stamp(now), id);
        if (count == 0) jdbc.update("INSERT INTO knowledge_index_event(document_id,state,updated_at) VALUES (?,'PENDING',?)", id, stamp(now));
    }
    public List<KnowledgeDocument> published() {
        return jdbc.query("SELECT * FROM knowledge_document WHERE status='PUBLISHED' ORDER BY id", DOCUMENT);
    }
    public List<String> pendingIndex(int limit) {
        return jdbc.queryForList("SELECT document_id FROM knowledge_index_event WHERE state<>'READY' ORDER BY updated_at LIMIT ?", String.class, limit);
    }
    public void indexResult(String id, boolean success, String error, Instant now) {
        jdbc.update("UPDATE knowledge_index_event SET state=?,attempts=attempts+1,last_error=?,updated_at=? WHERE document_id=?",
            success ? "READY" : "FAILED", error, stamp(now), id);
    }
    public void audit(String actor, String action, String target, Object details, Instant now) {
        jdbc.update("INSERT INTO support_audit VALUES (?,?,?,?,?,?)", UUID.randomUUID().toString(), actor, action,
                    target, json.write(details), stamp(now));
    }
    private static Timestamp stamp(Instant value) { return value == null ? null : Timestamp.from(value); }
}
