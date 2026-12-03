package com.hmdp.support.knowledge;

import com.hmdp.support.business.BusinessGateway;
import com.hmdp.support.common.SupportException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/** Rebuildable desired-state queue: published DB knowledge is authoritative even after a crash. */
@Service
public class PolicyDeliveryService {
    private final JdbcTemplate jdbc;
    private final KnowledgeRepository repository;
    private final BusinessGateway business;
    private final Clock clock;
    private final boolean enabled;
    private final TransactionTemplate transaction;
    public PolicyDeliveryService(JdbcTemplate jdbc,KnowledgeRepository repository,BusinessGateway business,Clock clock,
                                  @Value("${support.worker-enabled:true}") boolean enabled,PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.repository=repository; this.business=business; this.clock=clock; this.enabled=enabled; transaction=new TransactionTemplate(manager);
    }
    @Scheduled(fixedDelayString="${support.policy-sync-ms:5000}") public void poll() { if(enabled) synchronize(); }
    public void synchronize() {
        var vouchers=jdbc.queryForList("SELECT DISTINCT voucher_id FROM knowledge_document WHERE topic='COUPON_POLICY' AND voucher_id IS NOT NULL",String.class);
        for(String voucher:vouchers) reconcile(voucher);
        var pending=jdbc.queryForList("SELECT voucher_id FROM support_policy_delivery WHERE state IN ('PENDING','FAILED','SYNCING') AND (lease_until IS NULL OR lease_until<?) ORDER BY updated_at LIMIT 20",String.class,stamp());
        for(String voucher:pending) deliver(voucher);
    }
    public Map<String,Object> status(String voucher) {
        var rows=jdbc.queryForList("SELECT sequence_no,document_id,state,attempts,error_code,updated_at FROM support_policy_delivery WHERE voucher_id=?",voucher);
        return rows.isEmpty()?Map.of("state","NOT_QUEUED"):rows.getFirst();
    }
    public void reconcile(String voucher) {
        try { jdbc.update("INSERT INTO support_policy_delivery(voucher_id,shop_id,sequence_no,fingerprint,state,updated_at) VALUES (?,'',0,'INITIAL','NEW',?)",voucher,stamp()); }
        catch(DuplicateKeyException exists) { /* Stable row serializes desired revisions. */ }
        transaction.executeWithoutResult(tx -> {
            var current=jdbc.queryForMap("SELECT * FROM support_policy_delivery WHERE voucher_id=? FOR UPDATE",voucher);
            var ids=jdbc.queryForList("SELECT id FROM knowledge_document WHERE voucher_id=? AND topic='COUPON_POLICY' AND status='PUBLISHED' AND valid_from<=? AND (valid_to IS NULL OR valid_to>?)",String.class,voucher,stamp(),stamp());
            if(ids.size()>1) { jdbc.update("UPDATE support_policy_delivery SET state='CONFLICT',error_code='POLICY_CONFLICT',updated_at=? WHERE voucher_id=?",stamp(),voucher); return; }
            KnowledgeDocument document=ids.isEmpty()?null:repository.find(ids.getFirst()).orElseThrow();
            String fingerprint=document==null?"WITHDRAWN":document.id()+":"+document.version()+":"+document.checksum();
            if(fingerprint.equals(current.get("fingerprint"))) {
                if(current.get("state").equals("CONFLICT")) jdbc.update("UPDATE support_policy_delivery SET state='PENDING',error_code=NULL,lease_until=NULL,updated_at=? WHERE voucher_id=?",stamp(),voucher);
                return;
            }
            String shop=document==null?(String)current.get("shop_id"):document.shopId();
            // A never-published draft has no upstream binding to withdraw.
            if(shop.isBlank()) return;
            jdbc.update("UPDATE support_policy_delivery SET shop_id=?,sequence_no=sequence_no+1,fingerprint=?,document_id=?,document_version=?,checksum=?,state='PENDING',lease_token=NULL,lease_until=NULL,attempts=0,error_code=NULL,updated_at=? WHERE voucher_id=?",
                shop,fingerprint,document==null?null:document.id(),document==null?null:document.version(),document==null?null:document.checksum(),stamp(),voucher);
        });
    }
    public void deliver(String voucher) {
        Map<String,Object> row=transaction.execute(tx -> {
            var current=jdbc.queryForMap("SELECT * FROM support_policy_delivery WHERE voucher_id=? FOR UPDATE",voucher);
            if(!Set.of("PENDING","FAILED","SYNCING").contains(current.get("state"))) return null;
            Timestamp until=(Timestamp)current.get("lease_until"); if(until!=null && until.toInstant().isAfter(clock.instant())) return null;
            String token=UUID.randomUUID().toString();
            jdbc.update("UPDATE support_policy_delivery SET state='SYNCING',lease_token=?,lease_until=?,attempts=attempts+1,updated_at=? WHERE voucher_id=?",token,Timestamp.from(clock.instant().plusSeconds(20)),stamp(),voucher);
            current.put("lease_token",token); return current;
        });
        if(row==null) return;
        long sequence=((Number)row.get("sequence_no")).longValue();
        try {
            business.bindPolicy((String)row.get("shop_id"),voucher,sequence,(String)row.get("document_id"),row.get("document_version")==null?null:((Number)row.get("document_version")).intValue(),(String)row.get("checksum"));
            jdbc.update("UPDATE support_policy_delivery SET state='READY',lease_until=NULL,error_code=NULL,updated_at=? WHERE voucher_id=? AND sequence_no=? AND lease_token=?",stamp(),voucher,sequence,row.get("lease_token"));
        } catch(RuntimeException failure) {
            String code=failure instanceof SupportException error?error.code():"POLICY_SYNC_FAILED";
            jdbc.update("UPDATE support_policy_delivery SET state='FAILED',error_code=?,lease_until=?,updated_at=? WHERE voucher_id=? AND sequence_no=? AND lease_token=?",code,Timestamp.from(clock.instant().plusSeconds(10)),stamp(),voucher,sequence,row.get("lease_token"));
        }
    }
    private Timestamp stamp() { return Timestamp.from(clock.instant()); }
}
