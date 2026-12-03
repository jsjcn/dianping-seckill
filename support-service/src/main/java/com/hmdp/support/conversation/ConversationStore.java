package com.hmdp.support.conversation;

import com.hmdp.support.agent.AgentPlan;
import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Repository
public class ConversationStore {
    public record Snapshot(String id,String ownerId,String mode,long version,TaskState task) {}
    public record Accepted(String messageId,long version,String state,String responseJson) {}
    public record Lease(String messageId,String conversationId,String ownerId,long version,String token,String latestMessage,int steps,int attempts) {}
    private final JdbcTemplate jdbc;
    private final Json json;
    private final Clock clock;
    private final TransactionTemplate transaction;
    public ConversationStore(JdbcTemplate jdbc,Json json,Clock clock,PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.json=json; this.clock=clock; this.transaction=new TransactionTemplate(manager);
    }
    public Snapshot create(Actor actor) {
        return transaction.execute(status -> {
            String id=UUID.randomUUID().toString(); var task=TaskState.create(AgentPlan.Intent.GENERAL); var now=stamp();
            jdbc.update("INSERT INTO support_conversation VALUES (?,?,?, ?,0,?,?)",id,actor.userId(),"BOT",task.taskId(),now,now);
            jdbc.update("INSERT INTO support_task VALUES (?,?,?,?)",task.taskId(),id,json.write(task),now);
            return new Snapshot(id,actor.userId(),"BOT",0,task);
        });
    }
    public Snapshot get(Actor actor,String id) { var snapshot=load(id,false); requireOwner(actor,snapshot); return snapshot; }
    public List<Snapshot> list(Actor actor) {
        return jdbc.queryForList("SELECT id FROM support_conversation WHERE owner_id=? ORDER BY updated_at DESC LIMIT 30",String.class,actor.userId())
            .stream().map(id -> load(id,false)).toList();
    }
    public Accepted accept(Actor actor,String id,long expected,String clientMessageId,String content) {
        if(clientMessageId==null || !clientMessageId.matches("[A-Za-z0-9_-]{1,80}") || content==null || content.isBlank() || content.length()>4000)
            throw new IllegalArgumentException("Invalid message");
        return transaction.execute(status -> {
            Snapshot current=load(id,true); requireOwner(actor,current);
            var existing=jdbc.queryForList("SELECT m.id,m.content_hash,t.expected_version,t.state,t.response_json FROM support_message m JOIN support_turn t ON t.message_id=m.id WHERE m.conversation_id=? AND m.client_message_id=?",id,clientMessageId);
            if(!existing.isEmpty()) {
                var row=existing.getFirst();
                if(!row.get("content_hash").equals(hash(content))) throw SupportException.conflict("MESSAGE_ID_REUSED","同一个消息编号不能对应不同内容");
                return new Accepted((String)row.get("id"),((Number)row.get("expected_version")).longValue(),(String)row.get("state"),(String)row.get("response_json"));
            }
            if(current.version()!=expected) throw SupportException.conflict("CONVERSATION_CHANGED","会话已更新，请刷新后重试");
            if(current.mode().equals("CLOSED")) throw SupportException.conflict("CONVERSATION_CLOSED","会话已经关闭");
            String messageId=UUID.randomUUID().toString(); long version=expected+1; var now=stamp();
            jdbc.update("INSERT INTO support_message VALUES (?,?,?,?,?,?,?,?)",messageId,id,clientMessageId,"USER",version*2,content,hash(content),now);
            jdbc.update("UPDATE support_turn SET state='STALE',updated_at=? WHERE conversation_id=? AND state IN ('PENDING','RUNNING')",now,id);
            String turnState=current.mode().equals("BOT") ? "PENDING" : "HUMAN_QUEUED";
            jdbc.update("INSERT INTO support_turn(message_id,conversation_id,expected_version,state,created_at,updated_at) VALUES (?,?,?,?,?,?)",messageId,id,version,turnState,now,now);
            if(turnState.equals("HUMAN_QUEUED")) {
                var activeCases=jdbc.queryForList("SELECT id FROM support_case WHERE conversation_id=? AND status<>'RESOLVED'",String.class,id);
                if(activeCases.size()==1) {
                    jdbc.update("INSERT INTO support_case_event VALUES (?,?,?,?,?,?)",UUID.randomUUID().toString(),activeCases.getFirst(),actor.userId(),"CUSTOMER_MESSAGE",content,now);
                    jdbc.update("UPDATE support_case SET state_version=state_version+1,updated_at=? WHERE id=?",now,activeCases.getFirst());
                }
            }
            jdbc.update("UPDATE support_conversation SET state_version=?,updated_at=? WHERE id=?",version,now,id);
            return new Accepted(messageId,version,turnState,null);
        });
    }
    public List<String> runnable() {
        return jdbc.queryForList("SELECT message_id FROM support_turn WHERE state='PENDING' OR (state='RUNNING' AND lease_until<?) ORDER BY created_at LIMIT 12",String.class,stamp());
    }
    public Optional<Lease> claim(String messageId) {
        return transaction.execute(status -> {
            var rows=jdbc.queryForList("SELECT conversation_id FROM support_turn WHERE message_id=?",messageId);
            if(rows.isEmpty()) return Optional.empty();
            String conversationId=(String)rows.getFirst().get("conversation_id");
            Snapshot current=load(conversationId,true);
            if(!current.mode().equals("BOT")) return Optional.empty();
            String token=UUID.randomUUID().toString(); var now=stamp();
            int changed=jdbc.update("UPDATE support_turn SET state='RUNNING',lease_token=?,lease_until=?,attempts=attempts+1,updated_at=? WHERE message_id=? AND expected_version=? AND (state='PENDING' OR (state='RUNNING' AND lease_until<?))",
                token,Timestamp.from(clock.instant().plusSeconds(90)),now,messageId,current.version(),now);
            if(changed!=1) return Optional.empty();
            String text=jdbc.queryForObject("SELECT content FROM support_message WHERE id=?",String.class,messageId);
            int steps=Objects.requireNonNull(jdbc.queryForObject("SELECT steps FROM support_turn WHERE message_id=?",Integer.class,messageId));
            int attempts=Objects.requireNonNull(jdbc.queryForObject("SELECT attempts FROM support_turn WHERE message_id=?",Integer.class,messageId));
            return Optional.of(new Lease(messageId,conversationId,current.ownerId(),current.version(),token,text,steps,attempts));
        });
    }
    public boolean isCurrent(Lease lease) {
        Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM support_turn t JOIN support_conversation c ON c.id=t.conversation_id WHERE t.message_id=? AND t.lease_token=? AND t.state='RUNNING' AND t.lease_until>? AND c.state_version=t.expected_version AND c.mode='BOT'",Integer.class,lease.messageId(),lease.token(),stamp());
        return count!=null && count==1;
    }
    public TaskState currentTask(Lease lease) { return load(lease.conversationId(),false).task(); }
    public List<ContextBuilder.Message> history(Actor actor,String id) {
        get(actor,id);
        var result=jdbc.query("SELECT id,role,content FROM support_message WHERE conversation_id=? ORDER BY sequence_no DESC,id DESC LIMIT 24",
            (rs,row) -> new ContextBuilder.Message(rs.getString(1),rs.getString(2),rs.getString(3)),id);
        Collections.reverse(result); return result;
    }
    public List<Map<String,Object>> timeline(Actor actor,String id) {
        get(actor,id);
        var result=jdbc.query("SELECT m.id,m.role,m.content,m.created_at,t.response_json FROM support_message m LEFT JOIN support_turn t "
            +"ON m.role='ASSISTANT' AND t.conversation_id=m.conversation_id AND m.sequence_no=t.expected_version*2+1 "
            +"WHERE m.conversation_id=? ORDER BY m.sequence_no DESC,m.id DESC LIMIT 100",(rs,n)-> {
                Map<String,Object> item=new LinkedHashMap<>(); item.put("id",rs.getString("id")); item.put("role",rs.getString("role")); item.put("content",rs.getString("content"));
                item.put("createdAt",rs.getTimestamp("created_at").toInstant()); String response=rs.getString("response_json"); item.put("response",response==null?Map.of():json.tree(response)); return item;
            },id);
        Collections.reverse(result); return result;
    }
    public List<Map<String,String>> otherTasks(Lease lease) {
        var current=load(lease.conversationId(),false).task();
        return jdbc.query("SELECT state_json FROM support_task WHERE conversation_id=? AND id<>? ORDER BY updated_at DESC LIMIT 10",
            (rs,row) -> { var task=json.read(rs.getString(1),TaskState.class); return Map.of("taskId",task.taskId(),"intent",task.intent().name(),"stage",task.stage().name()); },lease.conversationId(),current.taskId());
    }
    public TaskState resumable(Lease lease,String taskId) {
        var rows=jdbc.query("SELECT state_json FROM support_task WHERE id=? AND conversation_id=?",(rs,row)->json.read(rs.getString(1),TaskState.class),taskId,lease.conversationId());
        if(rows.isEmpty()) throw SupportException.forbidden(); return rows.getFirst();
    }
    public boolean checkpoint(Lease lease,TaskState task) {
        return transaction.execute(status -> {
            load(lease.conversationId(),true); if(!isCurrent(lease)) return false;
            saveTask(lease.conversationId(),task);
            jdbc.update("UPDATE support_turn SET steps=steps+1,lease_until=?,updated_at=? WHERE message_id=? AND lease_token=?",Timestamp.from(clock.instant().plusSeconds(90)),stamp(),lease.messageId(),lease.token());
            return true;
        });
    }
    public boolean finish(Lease lease,TaskState task,Object response,String visibleText,String mode) {
        if(!Set.of("BOT","WAITING_HUMAN").contains(mode)) throw new IllegalArgumentException("Invalid finish mode");
        return transaction.execute(status -> {
            load(lease.conversationId(),true); if(!isCurrent(lease)) return false;
            saveTask(lease.conversationId(),task); var now=stamp();
            jdbc.update("INSERT INTO support_message VALUES (?,?,NULL,?,?,?,?,?)",UUID.randomUUID().toString(),lease.conversationId(),"ASSISTANT",lease.version()*2+1,visibleText,hash(visibleText),now);
            jdbc.update("UPDATE support_turn SET state='DONE',response_json=?,updated_at=? WHERE message_id=? AND lease_token=?",json.write(response),now,lease.messageId(),lease.token());
            jdbc.update("UPDATE support_conversation SET mode=?,updated_at=? WHERE id=?",mode,now,lease.conversationId());
            return true;
        });
    }
    public Accepted turn(Actor actor,String conversationId,String messageId) {
        get(actor,conversationId);
        var rows=jdbc.query("SELECT message_id,expected_version,state,response_json FROM support_turn WHERE message_id=? AND conversation_id=?",
            (rs,row)->new Accepted(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4)),messageId,conversationId);
        if(rows.isEmpty()) throw new SupportException("TURN_NOT_FOUND","未找到这条消息",404); return rows.getFirst();
    }
    private void saveTask(String conversationId,TaskState task) {
        int updated=jdbc.update("UPDATE support_task SET state_json=?,updated_at=? WHERE id=? AND conversation_id=?",json.write(task),stamp(),task.taskId(),conversationId);
        if(updated==0) jdbc.update("INSERT INTO support_task VALUES (?,?,?,?)",task.taskId(),conversationId,json.write(task),stamp());
        jdbc.update("UPDATE support_conversation SET current_task_id=?,updated_at=? WHERE id=?",task.taskId(),stamp(),conversationId);
    }
    private Snapshot load(String id,boolean lock) {
        var rows=jdbc.queryForList("SELECT * FROM support_conversation WHERE id=?"+(lock?" FOR UPDATE":""),id);
        if(rows.isEmpty()) throw new SupportException("CONVERSATION_NOT_FOUND","未找到会话",404);
        var row=rows.getFirst(); String state=jdbc.queryForObject("SELECT state_json FROM support_task WHERE id=?",String.class,row.get("current_task_id"));
        return new Snapshot(id,(String)row.get("owner_id"),(String)row.get("mode"),((Number)row.get("state_version")).longValue(),json.read(state,TaskState.class));
    }
    private static void requireOwner(Actor actor,Snapshot current) { if(!actor.userId().equals(current.ownerId())) throw SupportException.forbidden(); }
    private Timestamp stamp() { return Timestamp.from(clock.instant()); }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
