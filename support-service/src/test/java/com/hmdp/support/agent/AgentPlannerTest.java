package com.hmdp.support.agent;

import com.hmdp.support.common.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class AgentPlannerTest {
    private final Json json=new Json(JsonMapper.builder().build());
    private AgentPlan valid() { return new AgentPlan(AgentPlan.Action.ASK_USER,AgentPlan.Intent.CANCEL_ORDER,false,"",List.of(),List.of("orderId"),"",AgentPlan.ReadTool.NONE,List.of(),""); }
    @Test void acceptsOnlyValidatedActionProposal() {
        LanguageModel model=mock(LanguageModel.class);
        when(model.propose(anyList(),anyMap(),any(java.time.Duration.class))).thenReturn(new LanguageModel.Reply("propose_step",json.write(valid()),"test",10,10));
        var planned=new AgentPlanner(model,json).plan("{}");
        assertThat(planned.plan().action()).isEqualTo(AgentPlan.Action.ASK_USER);
        assertThat(planned.attempts()).isEqualTo(1);
    }
    @Test void inventedWriteToolIsRejectedWithBoundedRepair() {
        LanguageModel model=mock(LanguageModel.class);
        when(model.propose(anyList(),anyMap(),any(java.time.Duration.class))).thenReturn(new LanguageModel.Reply("refund_now",json.write(valid()),"test",10,10));
        assertThatThrownBy(() -> new AgentPlanner(model,json).plan("{}"))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("AGENT_PLAN_INVALID");
        verify(model,times(2)).propose(anyList(),anyMap(),any(java.time.Duration.class));
    }
    @Test void unauthorizedUserIdFieldCannotEnterPlan() {
        LanguageModel model=mock(LanguageModel.class);
        String injected=json.write(valid()).replace("\"action\"","\"userId\":\"another-user\",\"action\"");
        when(model.propose(anyList(),anyMap(),any(java.time.Duration.class))).thenReturn(new LanguageModel.Reply("propose_step",injected,"test",10,10));
        assertThatThrownBy(() -> new AgentPlanner(model,json).plan("{}"))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("AGENT_PLAN_INVALID");
    }
    @Test void providerFailureDoesNotTurnIntoInventedPlan() {
        LanguageModel model=mock(LanguageModel.class);
        when(model.propose(anyList(),anyMap(),any(java.time.Duration.class))).thenThrow(SupportException.unavailable("LLM_TIMEOUT","timeout"));
        assertThatThrownBy(() -> new AgentPlanner(model,json).plan("{}"))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("LLM_TIMEOUT");
        verify(model,times(1)).propose(anyList(),anyMap(),any(java.time.Duration.class));
    }
    @Test void expiredTurnBudgetMakesNoProviderCall() {
        LanguageModel model=mock(LanguageModel.class);
        assertThatThrownBy(()->new AgentPlanner(model,json).plan("{}",java.time.Duration.ZERO)).isInstanceOf(SupportException.class).extracting("code").isEqualTo("LLM_DEADLINE");
        verifyNoInteractions(model);
    }
    @Test void historicSlotCopiesAreRepairedWithoutAcceptingThemAsNewUserStatements() {
        String latest="回到刚才的券，改成2026-12-02，其余条件不变";
        var stale=new AgentPlan(AgentPlan.Action.RETRIEVE,AgentPlan.Intent.COUPON_CONSULTATION,false,"old-task",
            List.of(new AgentPlan.SlotUpdate("voucherId","9002","券9002"),new AgentPlan.SlotUpdate("visitDate","2026-12-02","2026-12-02")),
            List.of(),"",AgentPlan.ReadTool.NONE,List.of(),"");
        var corrected=new AgentPlan(AgentPlan.Action.RETRIEVE,AgentPlan.Intent.COUPON_CONSULTATION,false,"old-task",
            List.of(new AgentPlan.SlotUpdate("visitDate","2026-12-02","2026-12-02")),List.of(),"",AgentPlan.ReadTool.NONE,List.of(),"");
        LanguageModel model=mock(LanguageModel.class);
        when(model.propose(anyList(),anyMap(),any(java.time.Duration.class))).thenReturn(
            new LanguageModel.Reply("propose_step",json.write(stale),"test",10,10),
            new LanguageModel.Reply("propose_step",json.write(corrected),"test",20,10));
        var result=new AgentPlanner(model,json).plan(json.write(java.util.Map.of("latestMessage",latest)));
        assertThat(result.attempts()).isEqualTo(2);assertThat(result.inputTokens()).isEqualTo(30);
        assertThat(result.plan().slotUpdates()).extracting(AgentPlan.SlotUpdate::name).containsExactly("visitDate");
        assertThat(result.plan().resumeTaskId()).isEqualTo("old-task");
        verify(model,times(2)).propose(anyList(),anyMap(),any(java.time.Duration.class));
    }
    @Test void repeatedUngroundedSlotsExhaustExistingRepairBudgetAndAskForClarification() {
        var invalid=new AgentPlan(AgentPlan.Action.CALL_READ_TOOL,AgentPlan.Intent.ORDER_QUERY,false,"",
            List.of(new AgentPlan.SlotUpdate("orderId","100","订单100")),List.of(),"",AgentPlan.ReadTool.GET_ORDER,List.of(),"");
        LanguageModel model=mock(LanguageModel.class);
        when(model.propose(anyList(),anyMap(),any(java.time.Duration.class))).thenReturn(new LanguageModel.Reply("propose_step",json.write(invalid),"test",10,10));
        assertThatThrownBy(()->new AgentPlanner(model,json).plan(json.write(java.util.Map.of("latestMessage","订单200"))))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("UNGROUNDED_SLOT");
        verify(model,times(2)).propose(anyList(),anyMap(),any(java.time.Duration.class));
    }
}
