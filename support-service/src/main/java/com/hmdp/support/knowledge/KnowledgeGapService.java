package com.hmdp.support.knowledge;

import com.hmdp.support.agent.*;
import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.*;
import com.hmdp.support.conversation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/** A suggestion cannot publish knowledge or declare success; closure requires a reviewed revision and regression. */
@Service
public class KnowledgeGapService {
    public record Gap(String id,String shopId,String voucherId,String kind,String question,String reasonCode,int occurrences,String status,
                      String linkedDocumentId,String regressionQuery,Map<String,String> conditions,String expectedResult,Object lastResult,long version,Instant updatedAt) {}
    public record Link(long expectedVersion,String documentId,String regressionQuery,Map<String,String> conditions,String expectedResult) {}
    private static final Set<String> CONDITIONS=Set.of("visitDate","visitTime","dineIn","reservationConfirmed","partySize","voucherCount");
    private static final Set<String> REASONS=Set.of("FAQ_COVERAGE_MISSING","FAQ_SOURCE_CHANGED","POLICY_COVERAGE_MISSING","POLICY_INCOMPLETE","POLICY_CONFLICT","EXCEPTION_CONFLICT");
    private final JdbcTemplate jdbc;
    private final KnowledgeRepository repository;
    private final KnowledgeService knowledge;
    private final FaqAnswerService faq;
    private final PolicyAnswerService policy;
    private final Json json;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final boolean workerEnabled;
    public KnowledgeGapService(JdbcTemplate jdbc,KnowledgeRepository repository,KnowledgeService knowledge,FaqAnswerService faq,PolicyAnswerService policy,
                               Json json,Clock clock,PlatformTransactionManager manager,@Value("${support.worker-enabled:true}") boolean workerEnabled) {
        this.jdbc=jdbc; this.repository=repository; this.knowledge=knowledge; this.faq=faq; this.policy=policy; this.json=json; this.clock=clock;
        this.transaction=new TransactionTemplate(manager); this.workerEnabled=workerEnabled;
    }
    public void capture(ConversationStore.Lease lease,TaskState task,String reason) {
        if(!REASONS.contains(reason)) return;
        String shop=Objects.toString(task.verifiedOrder().get("shopId"),Objects.toString(task.verifiedVoucher().get("shopId"),null));
        if(shop==null) return;
        String kind=reason.startsWith("FAQ_")?"FAQ":"POLICY";
        Map<String,String> conditions=new TreeMap<>(); task.values().forEach((key,value)->{if(CONDITIONS.contains(key)) conditions.put(key,value);});
        record("turn:"+lease.messageId(),shop,task.value("voucherId"),kind,kind.equals("FAQ")?FaqAnswerService.contextualQuestion(task,lease.latestMessage()):lease.latestMessage(),reason,conditions,"SYSTEM");
    }
    public Gap suggest(Actor actor,String caseId,String shop,String voucher,String question) {
        actor.requireScope(shop);
        if(question==null || question.isBlank() || question.length()>1500) throw new IllegalArgumentException("A focused business question is required");
        return record("case:"+caseId+":"+hash(question),shop,voucher,"FAQ",question,"HUMAN_FEEDBACK",Map.of(),actor.userId());
    }
    private Gap record(String source,String shop,String voucher,String kind,String question,String reason,Map<String,String> conditions,String actorId) {
        String redacted=redact(question); String fingerprint=hash(shop+"|"+Objects.toString(voucher,"")+"|"+kind+"|"+redacted.toLowerCase(Locale.ROOT).replaceAll("\\s+","")+"|"+json.write(new TreeMap<>(conditions)));
        String lock="gap:"+fingerprint; repository.ensurePolicyLock(lock);
        return transaction.execute(tx->{
            repository.lockPolicy(lock);
            var existingSource=jdbc.queryForList("SELECT gap_id FROM knowledge_gap_event WHERE source_id=?",String.class,source);
            if(!existingSource.isEmpty()) return load(existingSource.getFirst(),false);
            var existing=jdbc.queryForList("SELECT id FROM knowledge_gap WHERE fingerprint=?",String.class,fingerprint);
            String id;
            if(existing.isEmpty()) {
                id=UUID.randomUUID().toString();
                jdbc.update("INSERT INTO knowledge_gap(id,fingerprint,shop_id,voucher_id,kind,question_text,reason_code,conditions_json,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    id,fingerprint,shop,voucher,kind,redacted,reason,json.write(conditions),stamp(),stamp());
            } else {
                id=existing.getFirst(); var current=load(id,true);
                jdbc.update("UPDATE knowledge_gap SET occurrences=occurrences+1,state_version=state_version+1,last_result_json=NULL,status=?,updated_at=? WHERE id=?",
                    current.status().equals("RESOLVED")?"OPEN":current.status(),stamp(),id);
            }
            jdbc.update("INSERT INTO knowledge_gap_event VALUES(?,?,?)",source,id,stamp());
            repository.audit(actorId,"KNOWLEDGE_GAP_CAPTURED",id,Map.of("reason",reason,"kind",kind),clock.instant());
            return load(id,false);
        });
    }
    public List<Gap> list(Actor actor,String shop) {
        actor.requireScope(shop); reopenInvalidResolutions();
        return jdbc.queryForList("SELECT id FROM knowledge_gap WHERE shop_id=? ORDER BY updated_at DESC LIMIT 100",String.class,shop).stream().map(id->load(id,false)).toList();
    }
    public Gap link(Actor actor,String id,Link request) {
        var initial=load(id,false); actor.requireEditor(initial.shopId());
        var document=knowledge.require(request.documentId());
        if(document.status()!=KnowledgeDocument.Status.DRAFT || !document.authorId().equals(actor.userId())) throw SupportException.conflict("CORRECTION_DRAFT_REQUIRED","请关联由你编写且尚未提交的修订草稿");
        if(!document.shopId().equals(initial.shopId()) || (document.voucherId()!=null && !Objects.equals(document.voucherId(),initial.voucherId()))
            || (initial.kind().equals("POLICY") && (!document.topic().equals("COUPON_POLICY") || !Objects.equals(document.voucherId(),initial.voucherId())))
            || (initial.kind().equals("FAQ") && document.topic().equals("COUPON_POLICY"))) throw SupportException.forbidden();
        if(request.regressionQuery()==null || request.regressionQuery().isBlank() || request.regressionQuery().length()>1500 || request.conditions()==null
            || !CONDITIONS.containsAll(request.conditions().keySet()) || request.conditions().values().stream().anyMatch(v->v==null || v.length()>80)) throw new IllegalArgumentException("Invalid regression fixture");
        if(request.expectedResult()==null || (initial.kind().equals("FAQ") ? !Objects.equals(request.expectedResult(),"SUPPORTED") : !Set.of("ALLOWED","NOT_ALLOWED").contains(request.expectedResult()))) throw new IllegalArgumentException("Invalid expected result");
        return transaction.execute(tx->{
            var current=load(id,true); version(current,request.expectedVersion());
            if(current.status().equals("RESOLVED")) throw SupportException.conflict("GAP_ALREADY_RESOLVED","此缺口已验证解决");
            jdbc.update("UPDATE knowledge_gap SET linked_document_id=?,regression_query=?,conditions_json=?,expected_result=?,status='DRAFT_LINKED',last_result_json=NULL,state_version=state_version+1,updated_at=? WHERE id=?",
                document.id(),redact(request.regressionQuery()),json.write(request.conditions()),request.expectedResult(),stamp(),id);
            repository.audit(actor.userId(),"KNOWLEDGE_GAP_LINKED",id,Map.of("documentId",document.id()),clock.instant()); return load(id,false);
        });
    }
    public Gap verify(Actor actor,String id,long expected) {
        var initial=load(id,false); actor.requireReviewer(initial.shopId()); version(initial,expected);
        if(initial.linkedDocumentId()==null || initial.regressionQuery()==null) throw SupportException.conflict("GAP_NOT_LINKED","请先关联修订草稿和回归问题");
        var document=knowledge.require(initial.linkedDocumentId());
        if(document.authorId().equals(actor.userId())) throw new SupportException("SELF_REVIEW_DENIED","修订作者不能完成自己的回归审核",403);
        if(!document.appliesAt(clock.instant())) throw SupportException.conflict("CORRECTION_NOT_PUBLISHED","修订必须独立审核发布且当前有效，才能运行回归");
        Map<String,TaskState.Fact> slots=new HashMap<>();
        slots.put("shopId",new TaskState.Fact(initial.shopId(),TaskState.Source.BUSINESS_API,"REGRESSION_SCOPE","",clock.instant()));
        if(initial.voucherId()!=null) slots.put("voucherId",new TaskState.Fact(initial.voucherId(),TaskState.Source.BUSINESS_API,"REGRESSION_SCOPE","",clock.instant()));
        initial.conditions().forEach((key,value)->slots.put(key,new TaskState.Fact(value,TaskState.Source.USER_STATEMENT,"REVIEWED_TEST_FIXTURE",value,clock.instant())));
        Map<String,Object> entity=new HashMap<>(); entity.put("shopId",initial.shopId()); if(initial.voucherId()!=null) entity.put("voucherId",initial.voucherId());
        var task=new TaskState("regression:"+id,initial.kind().equals("FAQ")?AgentPlan.Intent.KNOWLEDGE_QUERY:AgentPlan.Intent.COUPON_CONSULTATION,
            TaskState.Stage.LOOKUP,slots,List.of(),Map.of(),entity,null,List.of(),List.of(),0);
        boolean passed; Map<String,Object> result;
        // Both embedding/LLM and rule evaluation execute before acquiring the result transaction locks.
        if(initial.kind().equals("FAQ")) {
            var answer=faq.answer(task,initial.regressionQuery(),Duration.ofSeconds(55));
            passed=answer.handoffReason()==null && answer.task().evidence().stream().anyMatch(e->e.documentId().equals(document.id()) && e.checksum().equals(document.checksum()));
            result=Map.of("passed",passed,"kind","FAQ","reason",Objects.toString(answer.handoffReason(),""),"documentIds",answer.task().evidence().stream().map(e->e.documentId()).toList());
        } else {
            var answer=policy.answer(task,initial.regressionQuery()); String actual=Objects.toString(answer.response().get("decision"),"UNKNOWN");
            passed=answer.handoffReason()==null && actual.equals(initial.expectedResult()) && answer.task().evidence().stream().anyMatch(e->e.documentId().equals(document.id()) && e.checksum().equals(document.checksum()));
            result=Map.of("passed",passed,"kind","POLICY","expected",initial.expectedResult(),"actual",actual,"reason",Objects.toString(answer.handoffReason(),""));
        }
        final boolean successful=passed; final Map<String,Object> outcome=result;
        return transaction.execute(tx->{
            repository.lockPolicy(document.policyKey()); var current=load(id,true); version(current,expected);
            var now=knowledge.require(document.id());
            if(!now.appliesAt(clock.instant()) || now.stateVersion()!=document.stateVersion() || !Objects.equals(current.linkedDocumentId(),document.id())) throw SupportException.conflict("REGRESSION_SOURCE_CHANGED","回归期间资料已变化，请重新核实");
            jdbc.update("INSERT INTO knowledge_gap_regression VALUES(?,?,?,?,?,?,?,?,?)",UUID.randomUUID().toString(),id,document.id(),document.version(),document.checksum(),actor.userId(),successful,json.write(outcome),stamp());
            jdbc.update("UPDATE knowledge_gap SET status=?,last_result_json=?,state_version=state_version+1,updated_at=? WHERE id=?",successful?"RESOLVED":"REGRESSION_FAILED",json.write(outcome),stamp(),id);
            repository.audit(actor.userId(),"KNOWLEDGE_GAP_REGRESSION",id,outcome,clock.instant()); return load(id,false);
        });
    }
    @Scheduled(fixedDelay=60000) public void scheduledRecheck() { if(workerEnabled) reopenInvalidResolutions(); }
    public int reopenInvalidResolutions() {
        return jdbc.update("UPDATE knowledge_gap SET status='OPEN',last_result_json=NULL,state_version=state_version+1,updated_at=? WHERE status='RESOLVED' AND NOT EXISTS "
            +"(SELECT 1 FROM knowledge_document d WHERE d.id=knowledge_gap.linked_document_id AND d.status='PUBLISHED' AND d.valid_from<=? AND (d.valid_to IS NULL OR d.valid_to>?))",stamp(),stamp(),stamp());
    }
    @SuppressWarnings("unchecked") private Gap load(String id,boolean lock) {
        var rows=jdbc.queryForList("SELECT * FROM knowledge_gap WHERE id=?"+(lock?" FOR UPDATE":""),id);
        if(rows.isEmpty()) throw new SupportException("KNOWLEDGE_GAP_NOT_FOUND","未找到知识改进记录",404);
        var row=rows.getFirst(); String last=(String)row.get("last_result_json");
        return new Gap(id,(String)row.get("shop_id"),(String)row.get("voucher_id"),(String)row.get("kind"),(String)row.get("question_text"),(String)row.get("reason_code"),
            ((Number)row.get("occurrences")).intValue(),(String)row.get("status"),(String)row.get("linked_document_id"),(String)row.get("regression_query"),
            json.read((String)row.get("conditions_json"),Map.class),(String)row.get("expected_result"),last==null?null:json.tree(last),((Number)row.get("state_version")).longValue(),((Timestamp)row.get("updated_at")).toInstant());
    }
    private static void version(Gap gap,long expected) { if(gap.version()!=expected) throw SupportException.conflict("GAP_CHANGED","知识改进记录已更新，请刷新后重试"); }
    private static String redact(String value) {
        String safe=value.replaceAll("(?i)[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}","[邮箱]")
            .replaceAll("(?<![0-9])1[3-9][0-9]{9}(?![0-9])","[手机号]").replaceAll("(?i)(订单|order)\\s*[#号:]?\\s*[0-9]{5,20}","订单[编号]")
            .replaceAll("(?i)(sk-[a-z0-9_-]{16,}|login:token:[a-z0-9-]+)","[凭据]");
        return safe.substring(0,Math.min(1500,safe.length()));
    }
    private static String hash(String value) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); } catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); } }
    private Timestamp stamp() { return Timestamp.from(clock.instant()); }
}
