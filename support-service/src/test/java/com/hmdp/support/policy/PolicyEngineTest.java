package com.hmdp.support.policy;

import org.junit.jupiter.api.Test;
import java.util.*;
import static com.hmdp.support.policy.PolicyRules.*;
import static org.assertj.core.api.Assertions.*;

class PolicyEngineTest {
    private final PolicyEngine engine=new PolicyEngine();
    private static Expr eq(String slot,String value) { return new Expr(Op.EQ,slot,List.of(value),null); }
    private static Expr all(Expr... children) { return new Expr(Op.ALL,null,null,List.of(children)); }
    private static PolicyRules rules(boolean complete,Expr condition,ExceptionRule... exceptions) { return new PolicyRules(complete,condition,List.of(exceptions)); }
    @Test void missingConditionIsUnknownAndOnlyMissingSlotsAreAsked() {
        var result=engine.evaluate(rules(true,all(eq("shopId","1"),eq("reservationConfirmed","true"))),Map.of("shopId","1"));
        assertThat(result.decision()).isEqualTo(Decision.UNKNOWN);
        assertThat(result.missingSlots()).containsExactly("reservationConfirmed");
    }
    @Test void explicitFailureNeedsNoUnrelatedFollowup() {
        var result=engine.evaluate(rules(true,all(eq("shopId","1"),eq("reservationConfirmed","true"))),Map.of("shopId","2"));
        assertThat(result.decision()).isEqualTo(Decision.NOT_ALLOWED);
        assertThat(result.missingSlots()).isEmpty();
    }
    @Test void incompleteImportedPolicyCannotAuthorizeUse() {
        assertThat(engine.evaluate(rules(false,all()),Map.of()).decision()).isEqualTo(Decision.UNKNOWN);
    }
    @Test void disallowExceptionOverridesSatisfiedBase() {
        var policy=rules(true,all(),new ExceptionRule("holiday",10,"节假日不可使用",eq("isHoliday","true"),Decision.NOT_ALLOWED));
        assertThat(engine.evaluate(policy,Map.of("isHoliday","true")).decision()).isEqualTo(Decision.NOT_ALLOWED);
        assertThat(engine.evaluate(policy,Map.of()).decision()).isEqualTo(Decision.UNKNOWN);
        assertThat(engine.evaluate(policy,Map.of("isHoliday","false")).decision()).isEqualTo(Decision.ALLOWED);
    }
    @Test void higherPriorityExplicitPermissionCanOverrideDenial() {
        var policy=rules(true,eq("shopId","1"),
            new ExceptionRule("closed",10,"通常不允许",all(),Decision.NOT_ALLOWED),
            new ExceptionRule("special",20,"特别开放日",eq("visitDate","2026-11-04"),Decision.ALLOWED));
        assertThat(engine.evaluate(policy,Map.of("visitDate","2026-11-04")).decision()).isEqualTo(Decision.ALLOWED);
        assertThat(engine.evaluate(policy,Map.of()).decision()).isEqualTo(Decision.UNKNOWN);
    }
    @Test void contradictoryEqualPriorityExceptionsNeverGuess() {
        var policy=rules(true,all(),new ExceptionRule("a",10,"允许",all(),Decision.ALLOWED),new ExceptionRule("b",10,"禁止",all(),Decision.NOT_ALLOWED));
        assertThat(engine.evaluate(policy,Map.of()).reason()).isEqualTo("EXCEPTION_CONFLICT");
    }
    @Test void orAndNotKeepThreeValuedLogic() {
        var either=new Expr(Op.ANY,null,null,List.of(eq("shopId","1"),eq("reservationConfirmed","true")));
        assertThat(engine.evaluate(rules(true,either),Map.of("shopId","1")).decision()).isEqualTo(Decision.ALLOWED);
        var not=new Expr(Op.NOT,null,null,List.of(eq("isHoliday","true")));
        assertThat(engine.evaluate(rules(true,not),Map.of()).decision()).isEqualTo(Decision.UNKNOWN);
    }
    @Test void overnightWindowAndExclusiveEnd() {
        var policy=rules(true,new Expr(Op.TIME_BETWEEN,"visitTime",List.of("22:00","02:00"),null));
        assertThat(engine.evaluate(policy,Map.of("visitTime","01:59")).decision()).isEqualTo(Decision.ALLOWED);
        assertThat(engine.evaluate(policy,Map.of("visitTime","02:00")).decision()).isEqualTo(Decision.NOT_ALLOWED);
        assertThat(engine.evaluate(policy,Map.of("visitTime","未知时间")).decision()).isEqualTo(Decision.UNKNOWN);
    }
    @Test void arbitraryModelGeneratedSlotsAreRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> engine.validate(rules(true,eq("executeSql","DROP TABLE"))));
    }
    @Test void invalidRuleRangeIsRejectedBeforePublication() {
        assertThatIllegalArgumentException().isThrownBy(() -> engine.validate(rules(true,new Expr(Op.DATE_BETWEEN,"visitDate",List.of("2026-12-31","2026-01-01"),null))));
    }
    @Test void unparsedBooleanCannotBeTreatedAsBusinessDenial() {
        assertThat(engine.evaluate(rules(true,eq("reservationConfirmed","true")),Map.of("reservationConfirmed","maybe")).decision()).isEqualTo(Decision.UNKNOWN);
        assertThatIllegalArgumentException().isThrownBy(() -> engine.validate(rules(true,eq("reservationConfirmed","yes"))));
    }
    @Test void weekdayIsDerivedFromDateInsteadOfConflictingUserLabel() {
        var policy=rules(true,new Expr(Op.DAY_OF_WEEK,"visitDate",List.of("1","2","3","4","5"),null));
        assertThat(engine.evaluate(policy,Map.of("visitDate","2026-11-04")).decision()).isEqualTo(Decision.ALLOWED);
        assertThat(engine.evaluate(policy,Map.of("visitDate","2026-11-07")).decision()).isEqualTo(Decision.NOT_ALLOWED);
    }
}
