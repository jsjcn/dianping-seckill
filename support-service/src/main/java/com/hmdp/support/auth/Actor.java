package com.hmdp.support.auth;

import com.hmdp.support.common.SupportException;
import java.util.Set;

/** Constructed by authentication adapters only, never from LLM output or request JSON. */
public record Actor(String userId, Role role, Set<String> shopIds) {
    public enum Role { CUSTOMER, AGENT, KNOWLEDGE_EDITOR, KNOWLEDGE_REVIEWER, ADMIN }
    public Actor { shopIds = Set.copyOf(shopIds); }
    public boolean isStaff() { return role != Role.CUSTOMER; }
    public boolean manages(String shopId) { return role == Role.ADMIN || shopIds.contains(shopId); }
    public void requireScope(String shopId) { if (!isStaff() || !manages(shopId)) throw SupportException.forbidden(); }
    public void requireEditor(String shopId) {
        requireScope(shopId);
        if (role != Role.KNOWLEDGE_EDITOR && role != Role.ADMIN) throw SupportException.forbidden();
    }
    public void requireReviewer(String shopId) {
        requireScope(shopId);
        if (role != Role.KNOWLEDGE_REVIEWER && role != Role.ADMIN) throw SupportException.forbidden();
    }
}
