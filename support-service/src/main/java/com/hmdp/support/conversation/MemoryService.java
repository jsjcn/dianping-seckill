package com.hmdp.support.conversation;

import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.SupportException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Service
public class MemoryService {
    public enum Key { LANGUAGE, RESPONSE_STYLE, PREFERRED_SHOP }
    public record Preferences(long version,List<ContextBuilder.Memory> items) {}
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate transaction;
    public MemoryService(JdbcTemplate jdbc,Clock clock,PlatformTransactionManager manager) { this.jdbc=jdbc; this.clock=clock; transaction=new TransactionTemplate(manager); }
    public Preferences get(Actor actor) {
        ensureOwner(actor.userId());
        return transaction.execute(tx -> {
            long version=lock(actor.userId());
            var rows=jdbc.query("SELECT id,preference_key,preference_value,source_message_id,expires_at FROM support_memory WHERE owner_id=? AND expires_at>? ORDER BY preference_key",
                (rs,n)->new ContextBuilder.Memory(rs.getString(1),rs.getString(2),rs.getString(3),Objects.toString(rs.getString(4),"USER_SETTINGS"),rs.getTimestamp(5).toInstant()),actor.userId(),Timestamp.from(clock.instant()));
            return new Preferences(version,rows);
        });
    }
    public Preferences put(Actor actor,Key key,String value,boolean explicitConsent,Instant expiresAt,String sourceMessageId,long expectedVersion) {
        if(!explicitConsent) throw SupportException.conflict("MEMORY_CONSENT_REQUIRED","请明确选择保存这项偏好");
        if(key==null || value==null || value.isBlank() || value.length()>200 || expiresAt==null || !expiresAt.isAfter(clock.instant()) || expiresAt.isAfter(clock.instant().plus(Duration.ofDays(90)))) throw new IllegalArgumentException("Invalid preference");
        if(key==Key.LANGUAGE && !Set.of("zh-CN","en").contains(value)) throw new IllegalArgumentException("Invalid language");
        if(key==Key.RESPONSE_STYLE && !Set.of("CONCISE","DETAILED").contains(value)) throw new IllegalArgumentException("Invalid response style");
        if(key==Key.PREFERRED_SHOP && !value.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Invalid preferred shop");
        ensureOwner(actor.userId());
        transaction.executeWithoutResult(tx -> {
            checkVersion(lock(actor.userId()),expectedVersion);
            if(sourceMessageId!=null) {
                Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM support_message m JOIN support_conversation c ON c.id=m.conversation_id WHERE m.id=? AND c.owner_id=? AND m.role='USER'",Integer.class,sourceMessageId,actor.userId());
                if(count==null || count!=1) throw SupportException.forbidden();
            }
            // Supersession removes the old value. No vector index or cached copy contains preferences.
            jdbc.update("DELETE FROM support_memory WHERE owner_id=? AND preference_key=?",actor.userId(),key.name());
            jdbc.update("INSERT INTO support_memory VALUES (?,?,?,?,?,?,?,?)",UUID.randomUUID().toString(),actor.userId(),key.name(),value,"EXPLICIT_OPT_IN",sourceMessageId,Timestamp.from(expiresAt),Timestamp.from(clock.instant()));
            jdbc.update("UPDATE support_memory_owner SET version=version+1 WHERE owner_id=?",actor.userId());
        });
        return get(actor);
    }
    public Preferences delete(Actor actor,String id,long expectedVersion) {
        ensureOwner(actor.userId());
        transaction.executeWithoutResult(tx -> {
            checkVersion(lock(actor.userId()),expectedVersion);
            if(jdbc.update("DELETE FROM support_memory WHERE id=? AND owner_id=?",id,actor.userId())!=1) throw new SupportException("MEMORY_NOT_FOUND","未找到这项偏好",404);
            jdbc.update("UPDATE support_memory_owner SET version=version+1 WHERE owner_id=?",actor.userId());
        }); return get(actor);
    }
    public int purgeExpired() { return jdbc.update("DELETE FROM support_memory WHERE expires_at<=?",Timestamp.from(clock.instant())); }
    private void ensureOwner(String owner) { try { jdbc.update("INSERT INTO support_memory_owner(owner_id,version) VALUES (?,0)",owner); } catch(DuplicateKeyException alreadyExists) { /* owner row serializes preference changes */ } }
    private long lock(String owner) { return Objects.requireNonNull(jdbc.queryForObject("SELECT version FROM support_memory_owner WHERE owner_id=? FOR UPDATE",Long.class,owner)); }
    private static void checkVersion(long actual,long expected) { if(actual!=expected) throw SupportException.conflict("MEMORY_CHANGED","偏好已更新，请刷新后重试"); }
}
