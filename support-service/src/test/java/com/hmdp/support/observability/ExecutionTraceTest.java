package com.hmdp.support.observability;

import com.hmdp.support.agent.*;
import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.*;
import com.hmdp.support.conversation.ConversationStore;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.hmdp.support.observability.ExecutionTrace.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE,properties={"support.index-path=./target/trace-test-index","support.index-retry-ms=600000","spring.datasource.url=jdbc:h2:mem:trace-test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@ActiveProfiles("test")
class ExecutionTraceTest {
    @Autowired ExecutionTrace traces;
    @Autowired ConversationStore conversations;
    @Autowired JdbcTemplate jdbc;
    @Autowired Json json;
    private final Actor customer=new Actor("101",Actor.Role.CUSTOMER,Set.of()),admin=new Actor("900",Actor.Role.ADMIN,Set.of());
    @BeforeEach void clean() { jdbc.update("DELETE FROM support_trace_event"); }
    private ConversationStore.Lease lease(String text) {
        var conversation=conversations.create(customer); var turn=conversations.accept(customer,conversation.id(),0,UUID.randomUUID().toString(),text);
        return conversations.claim(turn.messageId()).orElseThrow();
    }
    @Test void recordsBoundedGroundingRepairWithoutUserTextAndCleansScope() {
        String secret="private-text-13800000000"; var lease=lease(secret);
        var invalid=new AgentPlan(AgentPlan.Action.ASK_USER,AgentPlan.Intent.CANCEL_ORDER,false,"",List.of(new AgentPlan.SlotUpdate("orderId","100","from history")),List.of(),"",AgentPlan.ReadTool.NONE,List.of(),"");
        var valid=new AgentPlan(AgentPlan.Action.ASK_USER,AgentPlan.Intent.CANCEL_ORDER,false,"",List.of(),List.of("orderId"),"",AgentPlan.ReadTool.NONE,List.of(),"");
        LanguageModel model=mock(LanguageModel.class);
        when(model.propose(anyList(),anyMap(),any(Duration.class))).thenReturn(new LanguageModel.Reply("propose_step",json.write(invalid),"test",10,5),new LanguageModel.Reply("propose_step",json.write(valid),"test",20,5));
        try(var scope=traces.turn(lease)) {
            var result=new AgentPlanner(model,json).plan(json.write(Map.of("latestMessage",secret)));
            assertThat(result.attempts()).isEqualTo(2);
            emit(Event.MODEL,Code.PROPOSE_STEP,12,30,10,1);
            conversations.finish(lease,conversations.currentTask(lease),Map.of("text","done"),"done","BOT");
        }
        emit(Event.FAILURE,Code.OTHER);
        var entries=traces.list(admin,lease.conversationId(),200);
        assertThat(entries).extracting(Entry::event).containsExactly(Event.START,Event.PLAN_REPAIR,Event.PLAN_ACCEPTED,Event.MODEL,Event.END);
        assertThat(entries.get(1).code()).isEqualTo(Code.GROUNDING); assertThat(entries.getLast().code()).isEqualTo(Code.DONE);
        assertThat(json.write(entries)).doesNotContain(secret,"from history","13800000000");
        assertThat(entries.get(3).inputTokens()).isEqualTo(30);
    }
    @Test void parallelExecutionsDoNotMixAndExceptionCleanupWorks() throws Exception {
        var first=lease("one"); var second=lease("two"); var barrier=new CyclicBarrier(2);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var a=executor.submit(()-> { try(var scope=traces.turn(first)) { barrier.await(5,TimeUnit.SECONDS); emit(Event.READ_TOOL,Code.GET_ORDER); } return true; });
            var b=executor.submit(()-> { try(var scope=traces.turn(second)) { barrier.await(5,TimeUnit.SECONDS); emit(Event.READ_TOOL,Code.GET_SHOP); throw new IllegalStateException("private"); } });
            assertThat(a.get(10,TimeUnit.SECONDS)).isTrue(); assertThatThrownBy(()->b.get(10,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
        }
        assertThat(traces.list(admin,first.conversationId(),200)).extracting(Entry::code).contains(Code.GET_ORDER).doesNotContain(Code.GET_SHOP);
        assertThat(traces.list(admin,second.conversationId(),200)).extracting(Entry::code).contains(Code.GET_SHOP).doesNotContain(Code.GET_ORDER);
    }
    @Test void onlyAdministratorsCanReadAndQueriesAreBounded() {
        for(var role:Actor.Role.values()) if(role!=Actor.Role.ADMIN) {
            var actor=new Actor("1",role,Set.of("1"));
            assertThatThrownBy(()->traces.metrics(actor)).isInstanceOf(SupportException.class);
            assertThatThrownBy(()->traces.list(actor,UUID.randomUUID().toString(),100)).isInstanceOf(SupportException.class);
        }
        assertThatThrownBy(()->traces.list(admin,UUID.randomUUID().toString(),201)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->traces.list(admin,"arbitrary-user-text",100)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void retentionDeletesOnlyExpiredEntries() {
        var lease=lease("test"); try(var scope=traces.turn(lease)) { emit(Event.READ_TOOL,Code.GET_ORDER); }
        jdbc.update("UPDATE support_trace_event SET created_at=? WHERE event_type='START'",Timestamp.from(Instant.now().minus(Duration.ofDays(31))));
        traces.purge(); assertThat(traces.list(admin,lease.conversationId(),200)).extracting(Entry::event).containsExactly(Event.READ_TOOL,Event.END);
    }
    @Test void storageFailureDoesNotChangeWorkflowOutcomeAndIsCounted() {
        JdbcTemplate broken=mock(JdbcTemplate.class); when(broken.queryForObject(anyString(),eq(String.class),any(Object.class))).thenThrow(new IllegalStateException("private-value"));
        when(broken.batchUpdate(anyString(),anyList())).thenThrow(new IllegalStateException("private-value"));
        var recorder=new ExecutionTrace(broken,Clock.systemUTC(),30);
        assertThatCode(()-> { try(var scope=recorder.turn(lease("test"))) { emit(Event.PLAN_ACCEPTED,Code.ANSWER); } }).doesNotThrowAnyException();
        assertThat(recorder.metrics(admin).get("lostEventsSinceProcessStart")).isEqualTo(4L);
    }
}
