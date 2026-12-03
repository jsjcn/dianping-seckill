package com.hmdp.support.cases;

import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.*;
import com.hmdp.support.conversation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Service
public class CaseService {
    public record Case(String id,String conversationId,String ownerId,String shopId,String orderId,String reasonCode,String status,
                       String assigneeId,String userStatement,Object verifiedFacts,List<String> missingSlots,long version,Instant updatedAt) {}
    private final JdbcTemplate jdbc;
    private final Json json;
    private final Clock clock;
    private final ConversationStore conversations;
    private final com.hmdp.support.knowledge.KnowledgeGapService gaps;
    private final TransactionTemplate transaction;
    public CaseService(JdbcTemplate jdbc,Json json,Clock clock,ConversationStore conversations,com.hmdp.support.knowledge.KnowledgeGapService gaps,PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.json=json; this.clock=clock; this.conversations=conversations; this.gaps=gaps; transaction=new TransactionTemplate(manager);
    }
    public Optional<Case> handoff(ConversationStore.Lease lease,TaskState task,String reasonCode) {
        return transaction.execute(tx -> {
            lockConversation(lease.conversationId()); if(!conversations.isCurrent(lease)) return Optional.empty();
            var existing=jdbc.queryForList("SELECT id FROM support_case WHERE source_id=?",String.class,lease.messageId());
            String id=existing.isEmpty()?insert(lease,task,reasonCode):existing.getFirst();
            gaps.capture(lease,task,reasonCode);
            String text="已为你创建人工处理工单。坐席会查看已核实的订单信息和你提供的说明；尚未核实的事实已单独标记。";
            var state=task.withStage(TaskState.Stage.AWAITING_HUMAN);
            if(!conversations.finish(lease,state,Map.of("kind","HANDOFF","text",text,"caseId",id,"reasonCode",reasonCode),text,"WAITING_HUMAN")) throw SupportException.conflict("TURN_STALE","会话已更新");
            return Optional.of(load(id,false));
        });
    }
    private String insert(ConversationStore.Lease lease,TaskState task,String reason) {
        String id=UUID.randomUUID().toString(); Object shop=task.verifiedOrder().get("shopId"); if(shop==null) shop=task.verifiedVoucher().get("shopId");
        final Object caseShop=shop;
        var facts=Map.of("order",task.verifiedOrder(),"voucher",Objects.equals(shop,task.verifiedVoucher().get("shopId"))?task.verifiedVoucher():Map.of(),"policies",task.evidence().stream().filter(e->Objects.equals(e.shopId(),caseShop) || e.shopId().equals("PLATFORM")).map(e->Map.of("documentId",e.documentId(),"version",e.version(),"checksum",e.checksum())).toList());
        jdbc.update("INSERT INTO support_case(id,conversation_id,source_id,owner_id,shop_id,order_id,reason_code,status,user_statement,verified_facts_json,missing_slots_json,created_at,updated_at) VALUES (?,?,?,?,?,?,?,'OPEN',?,?,?,?,?)",
            id,lease.conversationId(),lease.messageId(),lease.ownerId(),shop,task.value("orderId"),reason,lease.latestMessage(),json.write(facts),json.write(task.missingSlots()),stamp(),stamp());
        event(id,"SYSTEM","CREATED",reason); return id;
    }
    public List<Case> list(Actor actor,boolean workbench) {
        if(!workbench) return jdbc.queryForList("SELECT id FROM support_case WHERE owner_id=? ORDER BY updated_at DESC LIMIT 50",String.class,actor.userId()).stream().map(id->load(id,false)).toList();
        requireAgent(actor);
        if(actor.role()==Actor.Role.ADMIN) return jdbc.queryForList("SELECT id FROM support_case ORDER BY updated_at DESC LIMIT 100",String.class).stream().map(id->load(id,false)).toList();
        if(actor.shopIds().isEmpty()) return List.of();
        String placeholders=String.join(",",Collections.nCopies(actor.shopIds().size(),"?"));
        return jdbc.queryForList("SELECT id FROM support_case WHERE shop_id IN ("+placeholders+") ORDER BY updated_at DESC LIMIT 100",String.class,actor.shopIds().toArray()).stream().map(id->load(id,false)).toList();
    }
    public void recoverUnknownOperations() {
        var ids=jdbc.queryForList("SELECT o.id FROM support_operation o WHERE o.state='NEEDS_REVIEW' AND NOT EXISTS (SELECT 1 FROM support_case c WHERE c.source_id=CONCAT('operation:',o.id)) LIMIT 12",String.class);
        for(String operationId:ids) transaction.executeWithoutResult(tx -> {
            var initial=jdbc.queryForMap("SELECT conversation_id FROM support_operation WHERE id=?",operationId);
            var conversation=lockConversation((String)initial.get("conversation_id"));
            var op=jdbc.queryForMap("SELECT * FROM support_operation WHERE id=? FOR UPDATE",operationId);
            if(!op.get("state").equals("NEEDS_REVIEW") || !jdbc.queryForList("SELECT id FROM support_case WHERE source_id=?",String.class,"operation:"+operationId).isEmpty()) return;
            String caseId=UUID.randomUUID().toString(),conversationId=(String)op.get("conversation_id");
            String statement="用户已确认取消订单 "+op.get("order_id")+"；请求结果仍未核实，必须核查原业务操作收据。";
            jdbc.update("INSERT INTO support_case(id,conversation_id,source_id,owner_id,order_id,reason_code,status,user_statement,verified_facts_json,missing_slots_json,created_at,updated_at) VALUES (?,?,?,?,?,'OPERATION_RESULT_UNKNOWN','OPEN',?,?,'[]',?,?)",
                caseId,conversationId,"operation:"+operationId,op.get("owner_id"),op.get("order_id"),statement,json.write(Map.of("operationId",operationId,"state","UNKNOWN","orderId",op.get("order_id"))),stamp(),stamp());
            long version=((Number)conversation.get("state_version")).longValue()+1;
            String text="取消请求的执行结果暂未确认，已创建人工核查工单。为避免重复操作，请等待收据核实。";
            jdbc.update("INSERT INTO support_message VALUES (?,?,NULL,?,?,?,?,?)",UUID.randomUUID().toString(),conversationId,"SYSTEM",version*2+1,text,hash(text),stamp());
            jdbc.update("UPDATE support_conversation SET state_version=?,mode='WAITING_HUMAN',updated_at=? WHERE id=?",version,stamp(),conversationId);
            jdbc.update("UPDATE support_turn SET state='STALE',updated_at=? WHERE conversation_id=? AND state IN ('PENDING','RUNNING')",stamp(),conversationId);
            event(caseId,"SYSTEM","CREATED","OPERATION_RESULT_UNKNOWN");
        });
    }
    public Object detail(Actor actor,String id) {
        var current=load(id,false); canRead(actor,current);
        // A scoped merchant agent must not receive other tasks/merchants from the whole conversation.
        List<ContextBuilder.Message> messages=new ArrayList<>();
        messages.add(new ContextBuilder.Message("initial-"+id,"USER",current.userStatement()));
        messages.addAll(jdbc.query("SELECT id,kind,content FROM support_case_event WHERE case_id=? AND kind IN ('CUSTOMER_MESSAGE','REPLIED','RESOLVED') ORDER BY created_at,id",
            (rs,n)->new ContextBuilder.Message(rs.getString(1),rs.getString(2).equals("CUSTOMER_MESSAGE")?"USER":"HUMAN",rs.getString(3)),id));
        var events=jdbc.queryForList("SELECT actor_id,kind,content,created_at FROM support_case_event WHERE case_id=? ORDER BY created_at,id",id);
        return Map.of("case",current,"messages",messages,"events",events);
    }
    public Object suggestKnowledge(Actor actor,String id,long expected,String question) {
        var initial=load(id,false); staffScope(actor,initial);
        return transaction.execute(tx -> {
            lockConversation(initial.conversationId()); var current=load(id,true); staffScope(actor,current); version(current,expected);
            if(current.shopId()==null) throw SupportException.conflict("CASE_SCOPE_MISSING","需要先核实问题所属门店");
            if(actor.role()!=Actor.Role.ADMIN && !Objects.equals(actor.userId(),current.assigneeId())) throw SupportException.forbidden();
            String voucher=null;
            if(current.verifiedFacts() instanceof tools.jackson.databind.JsonNode facts) {
                voucher=facts.path("voucher").path("voucherId").asText(null);
                if(voucher==null) voucher=facts.path("order").path("voucherId").asText(null);
            }
            var gap=gaps.suggest(actor,id,current.shopId(),voucher,question);
            if(jdbc.queryForObject("SELECT COUNT(*) FROM support_case_event WHERE case_id=? AND kind='KNOWLEDGE_SUGGESTED' AND content=?",Integer.class,id,gap.id())==0) {
                event(id,actor.userId(),"KNOWLEDGE_SUGGESTED",gap.id());
                jdbc.update("UPDATE support_case SET state_version=state_version+1,updated_at=? WHERE id=?",stamp(),id);
            }
            return gap;
        });
    }
    public Case claim(Actor actor,String id,long expected) {
        var initial=load(id,false); staffScope(actor,initial);
        return transaction.execute(tx -> {
            lockConversation(initial.conversationId()); var current=load(id,true); staffScope(actor,current); version(current,expected);
            if(current.status().equals("RESOLVED") || (current.assigneeId()!=null && !current.assigneeId().equals(actor.userId()))) throw SupportException.conflict("CASE_ALREADY_ASSIGNED","工单已被其他坐席领取或已结束");
            jdbc.update("UPDATE support_case SET assignee_id=?,status='ASSIGNED',state_version=state_version+1,updated_at=? WHERE id=?",actor.userId(),stamp(),id);
            jdbc.update("UPDATE support_conversation SET mode='HUMAN',state_version=state_version+1,updated_at=? WHERE id=?",stamp(),current.conversationId());
            jdbc.update("UPDATE support_turn SET state='STALE',updated_at=? WHERE conversation_id=? AND state IN ('PENDING','RUNNING')",stamp(),current.conversationId());
            event(id,actor.userId(),"CLAIMED",""); return load(id,false);
        });
    }
    public Case customerMessage(Actor actor,String id,long expected,String messageId,String text) {
        if(messageId==null || !messageId.matches("[A-Za-z0-9_-]{1,36}") || text==null || text.isBlank() || text.length()>4000) throw new IllegalArgumentException("Invalid case message");
        var initial=load(id,false); if(!initial.ownerId().equals(actor.userId())) throw SupportException.forbidden();
        return transaction.execute(tx -> {
            var conversation=lockConversation(initial.conversationId()); var current=load(id,true);
            String clientKey="case:"+id+":"+messageId;
            var duplicate=jdbc.queryForList("SELECT content_hash FROM support_message WHERE conversation_id=? AND client_message_id=?",String.class,current.conversationId(),clientKey);
            if(!duplicate.isEmpty()) { if(!duplicate.getFirst().equals(hash(text))) throw SupportException.conflict("MESSAGE_ID_REUSED","同一消息编号不能对应不同内容"); return current; }
            version(current,expected); if(current.status().equals("RESOLVED")) throw SupportException.conflict("CASE_RESOLVED","工单已结束，请新建咨询");
            long next=((Number)conversation.get("state_version")).longValue()+1;
            jdbc.update("INSERT INTO support_message VALUES (?,?,?,?,?,?,?,?)",UUID.randomUUID().toString(),current.conversationId(),clientKey,"USER",next*2,text,hash(text),stamp());
            jdbc.update("UPDATE support_conversation SET state_version=?,updated_at=? WHERE id=?",next,stamp(),current.conversationId());
            jdbc.update("UPDATE support_case SET state_version=state_version+1,status=?,updated_at=? WHERE id=?",current.assigneeId()==null?"OPEN":"ASSIGNED",stamp(),id);
            event(id,actor.userId(),"CUSTOMER_MESSAGE",text); return load(id,false);
        });
    }
    public Case reply(Actor actor,String id,long expected,String messageId,String text,boolean resolve) {
        if(messageId==null || !messageId.matches("[A-Za-z0-9_-]{1,74}") || text==null || text.isBlank() || text.length()>4000) throw new IllegalArgumentException("Invalid human reply");
        var initial=load(id,false); staffScope(actor,initial);
        return transaction.execute(tx -> {
            var conversation=lockConversation(initial.conversationId()); var current=load(id,true); staffScope(actor,current);
            if(!actor.userId().equals(current.assigneeId())) throw SupportException.forbidden();
            String clientKey="staff:"+messageId;
            var duplicate=jdbc.queryForList("SELECT content_hash FROM support_message WHERE conversation_id=? AND client_message_id=?",String.class,current.conversationId(),clientKey);
            if(!duplicate.isEmpty()) {
                if(!duplicate.getFirst().equals(hash(text+"\nresolve="+resolve))) throw SupportException.conflict("MESSAGE_ID_REUSED","回复编号已被其他内容使用");
                return current;
            }
            version(current,expected); if(current.status().equals("RESOLVED")) throw SupportException.conflict("CASE_RESOLVED","工单已经结束");
            long next=((Number)conversation.get("state_version")).longValue()+1;
            jdbc.update("INSERT INTO support_message VALUES (?,?,?,?,?,?,?,?)",UUID.randomUUID().toString(),current.conversationId(),clientKey,"HUMAN",next*2+1,text,hash(text+"\nresolve="+resolve),stamp());
            Integer otherOpen=jdbc.queryForObject("SELECT COUNT(*) FROM support_case WHERE conversation_id=? AND id<>? AND status<>'RESOLVED'",Integer.class,current.conversationId(),id);
            jdbc.update("UPDATE support_conversation SET mode=?,state_version=?,updated_at=? WHERE id=?",resolve && Objects.equals(otherOpen,0)?"BOT":"HUMAN",next,stamp(),current.conversationId());
            jdbc.update("UPDATE support_case SET status=?,state_version=state_version+1,updated_at=? WHERE id=?",resolve?"RESOLVED":"WAITING_USER",stamp(),id);
            event(id,actor.userId(),resolve?"RESOLVED":"REPLIED",text); return load(id,false);
        });
    }
    private Case load(String id,boolean lock) {
        var rows=jdbc.query("SELECT * FROM support_case WHERE id=?"+(lock?" FOR UPDATE":""),(rs,n)->new Case(rs.getString("id"),rs.getString("conversation_id"),rs.getString("owner_id"),rs.getString("shop_id"),rs.getString("order_id"),rs.getString("reason_code"),rs.getString("status"),rs.getString("assignee_id"),rs.getString("user_statement"),json.tree(rs.getString("verified_facts_json")),List.of(json.read(rs.getString("missing_slots_json"),String[].class)),rs.getLong("state_version"),rs.getTimestamp("updated_at").toInstant()),id);
        if(rows.isEmpty()) throw new SupportException("CASE_NOT_FOUND","未找到工单",404); return rows.getFirst();
    }
    private static void canRead(Actor actor,Case item) { if(!actor.userId().equals(item.ownerId())) staffScope(actor,item); }
    private static void requireAgent(Actor actor) { if(actor.role()!=Actor.Role.ADMIN && actor.role()!=Actor.Role.AGENT) throw SupportException.forbidden(); }
    private static void staffScope(Actor actor,Case item) { requireAgent(actor); if(actor.role()!=Actor.Role.ADMIN && (item.shopId()==null || !actor.shopIds().contains(item.shopId()))) throw SupportException.forbidden(); }
    private static void version(Case current,long expected) { if(current.version()!=expected) throw SupportException.conflict("CASE_CHANGED","工单已更新，请刷新后重试"); }
    private Map<String,Object> lockConversation(String id) { return jdbc.queryForMap("SELECT * FROM support_conversation WHERE id=? FOR UPDATE",id); }
    private Timestamp stamp() { return Timestamp.from(clock.instant()); }
    private void event(String id,String actor,String kind,String text) { jdbc.update("INSERT INTO support_case_event VALUES (?,?,?,?,?,?)",UUID.randomUUID().toString(),id,actor,kind,text,stamp()); }
    private static String hash(String value) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); } catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); } }
}
