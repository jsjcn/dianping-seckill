package com.hmdp.support;

import com.hmdp.service.seckill.OrderRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.sql.Timestamp;
import java.util.*;

@Component
@ConditionalOnProperty(name="support.bridge-enabled",havingValue="true")
public class PurchasePolicySnapshots {
    private final JdbcTemplate jdbc;
    public PurchasePolicySnapshots(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    @Transactional(rollbackFor=Exception.class)
    public Map<String,Object> bindForShop(long shop,long voucher,long sequence,String documentId,Integer version,String checksum) {
        List<Long> owners=jdbc.queryForList("SELECT shop_id FROM tb_voucher WHERE id=? FOR UPDATE",Long.class,voucher);
        if(owners.isEmpty() || owners.get(0)!=shop) throw new BridgeException("VOUCHER_SCOPE_MISMATCH",403);
        return bind(voucher,sequence,documentId,version,checksum);
    }
    /** Runs within order creation. A missing historical binding stays missing, never backfilled. */
    public void capture(OrderRequest request) {
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT binding_version,document_id,document_version,checksum,effective_at FROM tb_support_policy_binding "
            +"WHERE voucher_id=? AND effective_at<=FROM_UNIXTIME(?) ORDER BY binding_version DESC LIMIT 1",request.getVoucherId(),java.math.BigDecimal.valueOf(request.getAcceptedAt(),3));
        if(rows.isEmpty() || rows.get(0).get("document_id")==null) return;
        Map<String,Object> row=rows.get(0);
        jdbc.update("INSERT INTO tb_order_policy_snapshot(order_id,voucher_id,document_id,document_version,checksum,policy_bound_at) "
            +"SELECT ?,voucher_id,document_id,document_version,checksum,effective_at FROM tb_support_policy_binding WHERE voucher_id=? AND binding_version=?",
            request.getId(),request.getVoucherId(),row.get("binding_version"));
    }
    /** Append-only publication bridge. Null document is a withdrawal tombstone, not a delete. */
    @Transactional(rollbackFor=Exception.class)
    public Map<String,Object> bind(long voucher,long sequence,String documentId,Integer version,String checksum) {
        if(sequence<1 || (documentId!=null && (!documentId.matches("[a-fA-F0-9-]{36}") || version==null || version<1 || checksum==null || !checksum.matches("[a-f0-9]{64}"))))
            throw new BridgeException("INVALID_POLICY_BINDING",400);
        if(documentId==null && (version!=null || checksum!=null)) throw new BridgeException("INVALID_POLICY_BINDING",400);
        if(jdbc.queryForList("SELECT id FROM tb_voucher WHERE id=? FOR UPDATE",Long.class,voucher).isEmpty()) throw new BridgeException("VOUCHER_NOT_FOUND",404);
        List<Map<String,Object>> latest=jdbc.queryForList("SELECT * FROM tb_support_policy_binding WHERE voucher_id=? ORDER BY binding_version DESC LIMIT 1",voucher);
        if(!latest.isEmpty()) {
            Map<String,Object> row=latest.get(0); long current=((Number)row.get("binding_version")).longValue();
            if(current>sequence) throw new BridgeException("POLICY_BINDING_SUPERSEDED",409);
            if(current==sequence) {
                if(!Objects.equals(row.get("document_id"),documentId) || !Objects.equals(row.get("document_version"),version) || !Objects.equals(row.get("checksum"),checksum))
                    throw new BridgeException("POLICY_BINDING_PARAMETER_MISMATCH",409);
                return Collections.singletonMap("bindingVersion",sequence);
            }
        }
        jdbc.update("INSERT INTO tb_support_policy_binding(voucher_id,binding_version,document_id,document_version,checksum) VALUES (?,?,?,?,?)",voucher,sequence,documentId,version,checksum);
        return Collections.singletonMap("bindingVersion",sequence);
    }
}
