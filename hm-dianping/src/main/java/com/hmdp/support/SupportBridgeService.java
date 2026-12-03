package com.hmdp.support;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.service.seckill.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.util.*;

@Service
public class SupportBridgeService {
    private final JdbcTemplate jdbc;
    private final OrderTransactionService orders;
    private final SeckillRedisStore redis;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    public SupportBridgeService(JdbcTemplate jdbc,OrderTransactionService orders,SeckillRedisStore redis,ObjectMapper json,PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.orders=orders; this.redis=redis; this.json=json; this.transaction=new TransactionTemplate(manager);
    }
    public Map<String,Object> shop(long id) {
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT id,name,address,open_hours FROM tb_shop WHERE id=?",id);
        if(rows.isEmpty()) throw new BridgeException("SHOP_NOT_FOUND",404);
        Map<String,Object> row=rows.get(0),result=new LinkedHashMap<>();
        result.put("shopId",String.valueOf(row.get("id"))); copy(row,result,"name","shopName");
        copy(row,result,"address","address"); copy(row,result,"open_hours","openHours"); return result;
    }
    public List<Map<String,Object>> shops() {
        List<Map<String,Object>> result=new ArrayList<>(); for(Long id:jdbc.queryForList("SELECT id FROM tb_shop ORDER BY id LIMIT 100",Long.class)) result.add(shop(id)); return result;
    }
    public Map<String,Object> voucher(long id) {
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT id,shop_id,title,sub_title,rules,pay_value,actual_value,CAST(type AS SIGNED) AS type,CAST(status AS SIGNED) AS status FROM tb_voucher WHERE id=?",id);
        if(rows.isEmpty()) throw new BridgeException("VOUCHER_NOT_FOUND",404);
        Map<String,Object> row=rows.get(0),result=new LinkedHashMap<>();
        result.put("voucherId",String.valueOf(row.get("id"))); result.put("shopId",String.valueOf(row.get("shop_id")));
        copy(row,result,"title","title"); copy(row,result,"sub_title","subtitle"); copy(row,result,"rules","unreviewedRules");
        copy(row,result,"pay_value","priceCents"); copy(row,result,"actual_value","faceValueCents");
        copy(row,result,"status","saleStatus"); result.put("source","BUSINESS_API"); return result;
    }
    public List<Map<String,Object>> vouchers(long shopId) {
        List<Map<String,Object>> result=new ArrayList<>();
        for(Long id:jdbc.queryForList("SELECT id FROM tb_voucher WHERE shop_id=? AND status=1 ORDER BY id LIMIT 30",Long.class,shopId)) result.add(voucher(id));
        return result;
    }
    public Map<String,Object> order(long owner,long id) {
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT o.id,o.user_id,o.voucher_id,CAST(o.status AS SIGNED) AS status,UNIX_TIMESTAMP(o.create_time)*1000 AS created_millis,v.shop_id,v.title,v.pay_value "
            +"FROM tb_voucher_order o LEFT JOIN tb_voucher v ON v.id=o.voucher_id WHERE o.id=? AND o.user_id=?",id,owner);
        if(rows.isEmpty()) {
            OrderRequest request=orders.find(id);
            if(request==null) request=redis.find(id);
            if(request==null || request.getUserId()!=owner) throw new BridgeException("ORDER_NOT_FOUND",404);
            Map<String,Object> result=new LinkedHashMap<>(); result.put("orderId",String.valueOf(id)); result.put("voucherId",String.valueOf(request.getVoucherId()));
            com.hmdp.dto.SeckillResult receipt=orders.result(id,owner);
            result.put("status",receipt==null?"PROCESSING":receipt.getState());
            result.put("policySnapshotStatus","MISSING"); result.put("observedAt",java.time.Instant.now().toString()); return result;
        }
        Map<String,Object> row=rows.get(0),result=new LinkedHashMap<>(); result.put("orderId",String.valueOf(id));
        result.put("voucherId",String.valueOf(row.get("voucher_id"))); if(row.get("shop_id")!=null) result.put("shopId",String.valueOf(row.get("shop_id")));
        result.put("status",status(((Number)row.get("status")).intValue())); copy(row,result,"title","voucherTitle");
        // The legacy schema stores no purchase price. Current catalog price is never reported as paid amount.
        if(row.get("created_millis")!=null) result.put("createdAt",java.time.Instant.ofEpochMilli(((Number)row.get("created_millis")).longValue()).toString());
        result.put("observedAt",java.time.Instant.now().toString());
        List<Map<String,Object>> snapshots=jdbc.queryForList("SELECT document_id,document_version,checksum,UNIX_TIMESTAMP(policy_bound_at)*1000 AS bound_millis FROM tb_order_policy_snapshot WHERE order_id=?",id);
        result.put("policySnapshotStatus",snapshots.isEmpty()?"MISSING":"CAPTURED");
        if(!snapshots.isEmpty()) {
            Map<String,Object> s=snapshots.get(0); result.put("purchasedPolicyId",s.get("document_id")); result.put("purchasedPolicyVersion",s.get("document_version"));
            result.put("purchasedPolicyChecksum",s.get("checksum")); result.put("policyBoundAt",java.time.Instant.ofEpochMilli(((Number)s.get("bound_millis")).longValue()).toString());
        }
        return result;
    }
    public List<Map<String,Object>> myOrders(long owner) {
        List<Map<String,Object>> result=new ArrayList<>();
        for(Long id:jdbc.queryForList("SELECT id FROM tb_voucher_order WHERE user_id=? ORDER BY create_time DESC,id DESC LIMIT 20",Long.class,owner)) result.add(order(owner,id));
        return result;
    }
    public Map<String,Object> operation(long owner,String id) {
        List<String> rows=jdbc.queryForList("SELECT result_json FROM tb_support_operation WHERE operation_id=? AND user_id=?",String.class,id,owner);
        if(rows.isEmpty()) throw new BridgeException("OPERATION_NOT_FOUND",404);
        if(rows.get(0)==null) return Collections.singletonMap("state","PENDING"); return decode(rows.get(0));
    }
    public Map<String,Object> cancel(long owner,String operationId,long orderId,String parameterHash) {
        if(!operationId.matches("[a-fA-F0-9-]{36}") || !hash(owner,orderId).equals(parameterHash)) throw new BridgeException("INVALID_OPERATION",400);
        List<Map<String,Object>> saved=jdbc.queryForList("SELECT user_id,order_id,parameter_hash,result_json FROM tb_support_operation WHERE operation_id=?",operationId);
        if(!saved.isEmpty()) {
            Map<String,Object> previous=saved.get(0);
            if(((Number)previous.get("user_id")).longValue()!=owner) throw new BridgeException("OPERATION_NOT_FOUND",404);
            if(((Number)previous.get("order_id")).longValue()!=orderId || !previous.get("parameter_hash").equals(parameterHash)) throw new BridgeException("OPERATION_PARAMETER_MISMATCH",409);
            if(previous.get("result_json")!=null) return decode((String)previous.get("result_json"));
        }
        // Read-only Redis fallback is outside the DB transaction. It never supplies ownership from a client.
        OrderRequest durable=orders.find(orderId); final OrderRequest request=durable==null?redis.find(orderId):durable;
        if(request!=null && request.getUserId()!=owner) throw new BridgeException("ORDER_NOT_FOUND",404);
        return transaction.execute(tx -> {
            jdbc.update("INSERT INTO tb_support_operation(operation_id,user_id,order_id,parameter_hash,state) VALUES(?,?,?,?,'PENDING') ON DUPLICATE KEY UPDATE operation_id=operation_id",operationId,owner,orderId,parameterHash);
            Map<String,Object> row=jdbc.queryForMap("SELECT * FROM tb_support_operation WHERE operation_id=? FOR UPDATE",operationId);
            if(((Number)row.get("user_id")).longValue()!=owner) throw new BridgeException("OPERATION_NOT_FOUND",404);
            if(!row.get("parameter_hash").equals(parameterHash) || ((Number)row.get("order_id")).longValue()!=orderId) throw new BridgeException("OPERATION_PARAMETER_MISMATCH",409);
            if(row.get("result_json")!=null) return decode((String)row.get("result_json"));
            String outcome=request==null?"ORDER_NOT_FOUND":orders.cancelWithOutcome(request,false);
            boolean success=Arrays.asList("CANCELLED","ALREADY_CANCELLED","CANCELLED_BEFORE_CREATION").contains(outcome);
            Map<String,Object> result=new LinkedHashMap<>(); result.put("operationId",operationId); result.put("orderId",String.valueOf(orderId));
            result.put("parameterHash",parameterHash); result.put("state",success?"SUCCEEDED":"REJECTED"); result.put("code",outcome);
            jdbc.update("UPDATE tb_support_operation SET state=?,result_code=?,result_json=?,completed_at=CURRENT_TIMESTAMP(6) WHERE operation_id=?",
                result.get("state"),outcome,encode(result),operationId);
            return result;
        });
    }
    public static String hash(long owner,long order) {
        try {
            byte[] bytes=MessageDigest.getInstance("SHA-256").digest(("CANCEL_ORDER\n"+owner+"\n"+order).getBytes(StandardCharsets.UTF_8));
            StringBuilder result=new StringBuilder(); for(byte b:bytes) result.append(String.format("%02x",b & 255)); return result.toString();
        } catch(Exception impossible) { throw new IllegalStateException(impossible); }
    }
    private Map<String,Object> decode(String value) { try { return json.readValue(value,new TypeReference<Map<String,Object>>(){}); } catch(Exception invalid) { throw new IllegalStateException("Invalid stored operation receipt"); } }
    private String encode(Object value) { try { return json.writeValueAsString(value); } catch(Exception invalid) { throw new IllegalStateException("Cannot serialize receipt"); } }
    private static void copy(Map<String,Object> from,Map<String,Object> to,String source,String target) { if(from.get(source)!=null) to.put(target,from.get(source)); }
    private static String status(int value) {
        switch(value) { case 1:return "UNPAID";case 2:return "PAID";case 3:return "USED";case 4:return "CANCELLED";case 5:return "REFUND_PENDING";case 6:return "REFUNDED";default:return "UNKNOWN"; }
    }
}
