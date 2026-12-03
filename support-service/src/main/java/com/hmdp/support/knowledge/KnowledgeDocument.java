package com.hmdp.support.knowledge;

import java.time.Instant;

/** All published revisions remain immutable; withdrawn material never answers a new question. */
public record KnowledgeDocument(
    String id, String policyKey, int version, String shopId, String voucherId, String topic,
    String title, String content, String rulesJson, Instant validFrom, Instant validTo,
    Status status, SourceKind sourceKind, String sourceUri, String authorId, String reviewerId,
    String checksum, long stateVersion, Instant createdAt
) {
    public static final String PLATFORM = "PLATFORM";
    public enum Status { DRAFT, IN_REVIEW, PUBLISHED, WITHDRAWN }
    public enum SourceKind { ORIGINAL_PROJECT, MERCHANT, PLATFORM, SYNTHETIC_DEMO, PUBLIC_DATASET }
    public boolean appliesAt(Instant time) {
        return status == Status.PUBLISHED && !time.isBefore(validFrom)
            && (validTo == null || time.isBefore(validTo));
    }
}
