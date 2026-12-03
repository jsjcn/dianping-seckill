package com.hmdp.support.business;

import com.hmdp.support.agent.AgentPlan;
import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.SupportException;
import com.hmdp.support.conversation.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE,properties={"support.business-token=operation-test-signing-key-minimum-32","support.index-path=./target/operation-test-index","support.index-retry-ms=600000","support.worker-enabled=false","spring.datasource.url=jdbc:h2:mem:operation-test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@ActiveProfiles("test")
class OperationServiceTest {
    @Autowired OperationService operations;
    @Autowired ConversationStore conversations;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean BusinessGateway business;
    private final Actor user=new Actor("101",Actor.Role.CUSTOMER,Set.of());
    private ConversationStore.Snapshot conversation;
    private ConversationStore.Lease lease;
    private TaskState state;
    @BeforeEach void setup() {
        for(String table:List.of("support_operation","support_turn","support_message","support_task","support_conversation")) jdbc.update("DELETE FROM "+table);
        conversation=conversations.create(user); var turn=conversations.accept(user,conversation.id(),0,"m","取消订单100"); lease=conversations.claim(turn.messageId()).orElseThrow();
        state=new TaskState(conversation.task().taskId(),AgentPlan.Intent.CANCEL_ORDER,TaskState.Stage.READY,
            Map.of("orderId",new TaskState.Fact("100",TaskState.Source.USER_STATEMENT,turn.messageId(),"订单100",Instant.now())),List.of(),Map.of("orderId","100","status","UNPAID"),Map.of(),null,List.of(),List.of(),1);
        conversations.checkpoint(lease,state);
        when(business.cancel(anyString(),anyString(),anyString(),anyString())).thenAnswer(call -> Map.of("operationId",call.getArgument(1),"orderId",call.getArgument(2),"parameterHash",call.getArgument(3),"state","SUCCEEDED","code","CANCELLED"));
    }
    private OperationService.View propose() { return operations.propose(lease,state); }
    private OperationService.View queue() { var view=propose(); return operations.confirm(user,view.id(),view.confirmationToken(),1); }
    private void expireLease(String id) { jdbc.update("UPDATE support_operation SET lease_until=? WHERE id=?",Timestamp.from(Instant.EPOCH),id); }
    @Test void proposingAndReplayingDoesNotExecuteUntilExplicitBoundConfirmation() {
        var view=propose(); assertThat(propose().id()).isEqualTo(view.id()); assertThat(operations.runnable()).isEmpty(); verifyNoInteractions(business);
        assertThatThrownBy(()->operations.confirm(user,view.id(),"forged",1)).isInstanceOf(SupportException.class);
        assertThat(operations.confirm(user,view.id(),view.confirmationToken(),1).state()).isEqualTo("QUEUED");
        operations.process(view.id()); operations.process(view.id());
        assertThat(operations.get(user,view.id()).state()).isEqualTo("SUCCEEDED"); verify(business,times(1)).cancel(eq("101"),eq(view.id()),eq("100"),anyString());
    }
    @Test void newerConversationMessageInvalidatesOldConfirmation() {
        var view=propose(); conversations.accept(user,conversation.id(),1,"next","换成订单200");
        assertThatThrownBy(()->operations.confirm(user,view.id(),view.confirmationToken(),1)).isInstanceOf(SupportException.class).extracting("code").isEqualTo("CONFIRMATION_STALE");
        verifyNoInteractions(business);
    }
    @Test void expiredProofAndDifferentOwnerCannotAuthorizeWrite() {
        var view=propose(); assertThatThrownBy(()->operations.get(new Actor("102",Actor.Role.ADMIN,Set.of()),view.id())).isInstanceOf(SupportException.class);
        jdbc.update("UPDATE support_operation SET expires_at=? WHERE id=?",Timestamp.from(Instant.EPOCH),view.id());
        assertThatThrownBy(()->operations.confirm(user,view.id(),view.confirmationToken(),1)).isInstanceOf(SupportException.class); verifyNoInteractions(business);
    }
    @Test void timeoutAfterUpstreamCommitReconcilesReceiptWithoutRepeatingWrite() {
        var op=queue(); when(business.cancel(anyString(),anyString(),anyString(),anyString())).thenThrow(SupportException.unavailable("BUSINESS_WRITE_UNKNOWN","timeout"));
        operations.process(op.id()); assertThat(operations.get(user,op.id()).state()).isEqualTo("UNKNOWN");
        when(business.operation("101",op.id())).thenReturn(Optional.of(Map.of("operationId",op.id(),"orderId","100","parameterHash",OperationService.parameterHash("101","100"),"state","SUCCEEDED","code","CANCELLED")));
        expireLease(op.id()); operations.process(op.id()); assertThat(operations.get(user,op.id()).state()).isEqualTo("SUCCEEDED");
        verify(business,times(1)).cancel(anyString(),anyString(),anyString(),anyString()); verify(business).operation("101",op.id());
    }
    @Test void crashedDispatcherAlsoReconcilesBeforeAnyFurtherWrite() {
        var op=queue(); jdbc.update("UPDATE support_operation SET state='EXECUTING',lease_until=? WHERE id=?",Timestamp.from(Instant.EPOCH),op.id());
        when(business.operation("101",op.id())).thenReturn(Optional.empty()); operations.process(op.id());
        verify(business,never()).cancel(anyString(),anyString(),anyString(),anyString()); assertThat(operations.get(user,op.id()).state()).isEqualTo("UNKNOWN");
        expireLease(op.id()); operations.process(op.id()); expireLease(op.id()); operations.process(op.id());
        assertThat(operations.get(user,op.id()).state()).isEqualTo("NEEDS_REVIEW"); assertThat(operations.runnable()).isEmpty();
    }
    @Test void mismatchedReceiptCannotBePresentedAsSuccess() {
        var op=queue(); when(business.cancel(anyString(),anyString(),anyString(),anyString())).thenReturn(Map.of("operationId",op.id(),"orderId","200","parameterHash","wrong","state","SUCCEEDED"));
        operations.process(op.id()); var result=operations.get(user,op.id()); assertThat(result.state()).isEqualTo("UNKNOWN"); assertThat(result.errorCode()).isEqualTo("OPERATION_RECEIPT_INVALID");
    }
}
