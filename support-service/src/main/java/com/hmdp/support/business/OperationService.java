package com.hmdp.support.business;

import com.hmdp.support.agent.*;
import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.*;
import static com.hmdp.support.observability.ExecutionTrace.*;
import com.hmdp.support.conversation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Service
public class OperationService {
    public record Operation(String id,String conversationId,String taskId,String ownerId,String orderId,String parameterHash,
                            long issuedVersion,Instant expiresAt,String state,String leaseToken,Instant leaseUntil,int attempts,String resultJson,String errorCode) {}
    public record View(String id,String orderId,String state,long issuedVersion,Instant expiresAt,String confirmationToken,Object receipt,String errorCode) {}
    private final JdbcTemplate jdbc;
    private final Json json;
    private final Clock clock;
    private final ConversationStore conversations;
    private final BusinessGateway business;
    private final String signingKey;
    private final TransactionTemplate transaction;
    public OperationService(JdbcTemplate jdbc,Json json,Clock clock,ConversationStore conversations,BusinessGateway business,
                            @Value("${support.business-token:}") String signingKey,PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.json=json; this.clock=clock; this.conversations=conversations; this.business=business; this.signingKey=signingKey;
        transaction=new TransactionTemplate(manager);
    }
    public View propose(ConversationStore.Lease lease,TaskState state) {
        if(signingKey.length()<32) throw SupportException.unavailable("BUSINESS_NOT_CONFIGURED","业务操作尚未配置");
        var plan=new AgentPlan(AgentPlan.Action.PROPOSE_ACTION,AgentPlan.Intent.CANCEL_ORDER,false,"",List.of(),List.of(),"",AgentPlan.ReadTool.NONE,List.of(),"");
        new ActionGate().validate(plan,state);
        return transaction.execute(tx -> {
            lockConversation(lease.conversationId());
            if(!conversations.isCurrent(lease)) throw SupportException.conflict("TURN_STALE","会话已更新，请重新确认操作");
            String hash=parameterHash(lease.ownerId(),state.value("orderId"));
            var existing=jdbc.queryForList("SELECT id FROM support_operation WHERE task_id=? AND issued_version=? AND kind='CANCEL_ORDER' AND parameter_hash=?",String.class,state.taskId(),lease.version(),hash);
            if(!existing.isEmpty()) return view(load(existing.getFirst(),false));
            String id=UUID.randomUUID().toString(); var now=stamp();
            jdbc.update("INSERT INTO support_operation(id,conversation_id,task_id,owner_id,kind,order_id,parameter_hash,issued_version,expires_at,state,created_at,updated_at) VALUES (?,?,?,?,'CANCEL_ORDER',?,?,?,?,'PROPOSED',?,?)",
                id,lease.conversationId(),state.taskId(),lease.ownerId(),state.value("orderId"),hash,lease.version(),Timestamp.from(clock.instant().plusSeconds(300)),now,now);
            return view(load(id,false));
        });
    }
    public View get(Actor actor,String id) { var op=load(id,false); owner(actor,op); return view(op); }
    public View confirm(Actor actor,String id,String proof,long expectedVersion) {
        // Lock order is conversation -> operation everywhere; no remote calls under DB locks.
        var initial=load(id,false); owner(actor,initial);
        return transaction.execute(tx -> {
            var conversation=lockConversation(initial.conversationId()); var op=load(id,true); owner(actor,op);
            if(!op.state().equals("PROPOSED")) return view(op);
            if(proof==null || !MessageDigest.isEqual(signature(op).getBytes(StandardCharsets.UTF_8),proof.getBytes(StandardCharsets.UTF_8))) throw SupportException.forbidden();
            if(!op.expiresAt().isAfter(clock.instant())) throw SupportException.conflict("CONFIRMATION_EXPIRED","确认已过期，请重新查询订单");
            if(!conversation.get("mode").equals("BOT") || ((Number)conversation.get("state_version")).longValue()!=op.issuedVersion()
                || expectedVersion!=op.issuedVersion() || !conversation.get("current_task_id").equals(op.taskId()))
                throw SupportException.conflict("CONFIRMATION_STALE","会话或处理对象已变化，请重新确认");
            jdbc.update("UPDATE support_operation SET state='QUEUED',updated_at=? WHERE id=? AND state='PROPOSED'",stamp(),id);
            return view(load(id,false));
        });
    }
    public List<String> runnable() {
        return jdbc.queryForList("SELECT id FROM support_operation WHERE state='QUEUED' OR (state IN ('EXECUTING','UNKNOWN') AND (lease_until IS NULL OR lease_until<?)) ORDER BY created_at LIMIT 12",String.class,stamp());
    }
    public void process(String id) {
        Operation op=transaction.execute(tx -> {
            var current=load(id,true); String token=UUID.randomUUID().toString();
            if(current.state().equals("QUEUED")) {
                jdbc.update("UPDATE support_operation SET state='EXECUTING',lease_token=?,lease_until=?,updated_at=? WHERE id=?",token,Timestamp.from(clock.instant().plusSeconds(30)),stamp(),id);
            } else if(Set.of("EXECUTING","UNKNOWN").contains(current.state()) && (current.leaseUntil()==null || current.leaseUntil().isBefore(clock.instant()))) {
                // A crashed dispatcher may already have committed at the business service. Only reconcile.
                jdbc.update("UPDATE support_operation SET state='UNKNOWN',lease_token=?,lease_until=?,reconcile_attempts=reconcile_attempts+1,updated_at=? WHERE id=?",token,Timestamp.from(clock.instant().plusSeconds(30)),stamp(),id);
            } else return null;
            return load(id,false);
        });
        if(op==null) return;
        try {
            if(op.state().equals("EXECUTING")) { emit(Event.WRITE,Code.OPERATION); complete(op,business.cancel(op.ownerId(),op.id(),op.orderId(),op.parameterHash())); }
            else {
                emit(Event.RECEIPT,Code.OPERATION);
                var receipt=business.operation(op.ownerId(),op.id());
                if(receipt.isPresent()) complete(op,receipt.get());
                else uncertain(op,"OPERATION_NOT_YET_FOUND");
            }
        } catch(SupportException error) { uncertain(op,error.code()); }
        catch(RuntimeException unexpected) { uncertain(op,"BUSINESS_EXECUTION_INTERRUPTED"); }
    }
    private void complete(Operation op,Map<String,Object> receipt) {
        if(!Objects.equals(receipt.get("operationId"),op.id()) || !Objects.equals(receipt.get("orderId"),op.orderId())
            || !Objects.equals(receipt.get("parameterHash"),op.parameterHash()) || !Set.of("SUCCEEDED","REJECTED").contains(Objects.toString(receipt.get("state"),"")))
            throw SupportException.unavailable("OPERATION_RECEIPT_INVALID","操作收据未通过校验，需要继续核实");
        Set<String> allowed=Objects.equals(receipt.get("state"),"SUCCEEDED")?Set.of("CANCELLED","ALREADY_CANCELLED","CANCELLED_BEFORE_CREATION"):Set.of("NOT_UNPAID","ORDER_FAILED","ORDER_NOT_FOUND");
        if(!allowed.contains(Objects.toString(receipt.get("code"),""))) throw SupportException.unavailable("OPERATION_RECEIPT_INVALID","操作结果与业务收据不一致");
        jdbc.update("UPDATE support_operation SET state=?,result_json=?,error_code=NULL,lease_until=NULL,updated_at=? WHERE id=? AND lease_token=? AND state IN ('EXECUTING','UNKNOWN')",
            receipt.get("state"),json.write(receipt),stamp(),op.id(),op.leaseToken());
    }
    private void uncertain(Operation op,String reason) {
        jdbc.update("UPDATE support_operation SET state=?,error_code=?,lease_until=?,updated_at=? WHERE id=? AND lease_token=? AND state IN ('EXECUTING','UNKNOWN')",
            op.attempts()>=3?"NEEDS_REVIEW":"UNKNOWN",reason,Timestamp.from(clock.instant().plusSeconds(15)),stamp(),op.id(),op.leaseToken());
    }
    private View view(Operation op) {
        String proof=op.state().equals("PROPOSED") && op.expiresAt().isAfter(clock.instant()) && signingKey.length()>=32?signature(op):"";
        return new View(op.id(),op.orderId(),op.state(),op.issuedVersion(),op.expiresAt(),proof,op.resultJson()==null?Map.of():json.tree(op.resultJson()),Objects.toString(op.errorCode(),""));
    }
    private Operation load(String id,boolean lock) {
        var rows=jdbc.query("SELECT * FROM support_operation WHERE id=?"+(lock?" FOR UPDATE":""),(rs,n) -> {
            var expiry=rs.getTimestamp("lease_until");
            return new Operation(rs.getString("id"),rs.getString("conversation_id"),rs.getString("task_id"),rs.getString("owner_id"),rs.getString("order_id"),rs.getString("parameter_hash"),
                rs.getLong("issued_version"),rs.getTimestamp("expires_at").toInstant(),rs.getString("state"),rs.getString("lease_token"),expiry==null?null:expiry.toInstant(),rs.getInt("reconcile_attempts"),rs.getString("result_json"),rs.getString("error_code"));
        },id);
        if(rows.isEmpty()) throw new SupportException("OPERATION_NOT_FOUND","未找到该操作",404); return rows.getFirst();
    }
    private Map<String,Object> lockConversation(String id) { return jdbc.queryForMap("SELECT * FROM support_conversation WHERE id=? FOR UPDATE",id); }
    private static void owner(Actor actor,Operation op) { if(!actor.userId().equals(op.ownerId())) throw SupportException.forbidden(); }
    private Timestamp stamp() { return Timestamp.from(clock.instant()); }
    private String signature(Operation op) {
        try {
            Mac mac=Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(signingKey.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            String data=String.join("\n","support-confirmation-v1",op.id(),op.ownerId(),op.conversationId(),op.taskId(),op.parameterHash(),Long.toString(op.issuedVersion()),op.expiresAt().toString());
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch(GeneralSecurityException impossible) { throw new IllegalStateException(impossible); }
    }
    public static String parameterHash(String owner,String order) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(("CANCEL_ORDER\n"+owner+"\n"+order).getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
