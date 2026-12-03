package com.hmdp.support.policy;

import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static com.hmdp.support.policy.PolicyRules.*;

@Component
public class PolicyEngine {
    private static final Set<String> SLOTS = Set.of("shopId","visitDate","visitTime","partySize","reservationConfirmed","dineIn","isHoliday","voucherCount");
    private enum Truth { TRUE, FALSE, UNKNOWN }
    private record Evaluation(Truth truth, Set<String> missing) {}
    public record Outcome(Decision decision, Set<String> missingSlots, String reason, List<String> matchedExceptionIds) {}

    public void validate(PolicyRules rules) {
        if (rules == null || rules.eligibility() == null || rules.exceptions() == null || rules.exceptions().size() > 32) throw new IllegalArgumentException("Invalid policy structure");
        validate(rules.eligibility(), 0);
        Set<String> ids = new HashSet<>();
        for (var exception : rules.exceptions()) {
            if (exception == null || exception.id() == null || !ids.add(exception.id()) || exception.explanation() == null
                || exception.explanation().isBlank() || exception.decision() == null || exception.decision() == Decision.UNKNOWN)
                throw new IllegalArgumentException("Invalid exception");
            validate(exception.when(), 0);
        }
    }
    private void validate(Expr expr, int depth) {
        if (expr == null || expr.op() == null || depth > 8) throw new IllegalArgumentException("Policy too complex");
        if (Set.of(Op.ALL, Op.ANY, Op.NOT).contains(expr.op())) {
            if (expr.args() == null || expr.args().size() > 32 || (expr.op()==Op.NOT && expr.args().size()!=1)
                || (expr.op()==Op.ANY && expr.args().isEmpty()) || expr.slot()!=null || (expr.values()!=null && !expr.values().isEmpty()))
                throw new IllegalArgumentException("Invalid logical clause");
            expr.args().forEach(child -> validate(child, depth+1)); return;
        }
        if (!SLOTS.contains(expr.slot()) || expr.values()==null || expr.values().isEmpty() || expr.values().size()>40
            || expr.values().stream().anyMatch(Objects::isNull) || (expr.args()!=null && !expr.args().isEmpty()))
            throw new IllegalArgumentException("Invalid rule slot");
        if (expr.op()==Op.EQ && expr.values().size()!=1) throw new IllegalArgumentException("EQ requires one value");
        if (expr.op()==Op.DAY_OF_WEEK) {
            if (!expr.slot().equals("visitDate") || expr.values().stream().anyMatch(v -> !v.matches("[1-7]"))) throw new IllegalArgumentException("Invalid weekday rule");
        } else if (expr.values().stream().anyMatch(value -> !validValue(expr.slot(),value))) throw new IllegalArgumentException("Invalid typed rule value");
        if (Set.of(Op.DATE_BETWEEN,Op.TIME_BETWEEN,Op.NUMBER_BETWEEN).contains(expr.op())) {
            if (expr.values().size()!=2) throw new IllegalArgumentException("Range requires two values");
            if (expr.op()==Op.DATE_BETWEEN && (!expr.slot().equals("visitDate") || LocalDate.parse(expr.values().getFirst()).isAfter(LocalDate.parse(expr.values().getLast())))) throw new IllegalArgumentException("Invalid date range");
            if (expr.op()==Op.TIME_BETWEEN) { if (!expr.slot().equals("visitTime") || expr.values().getFirst().equals(expr.values().getLast())) throw new IllegalArgumentException("Invalid time window"); LocalTime.parse(expr.values().getFirst()); LocalTime.parse(expr.values().getLast()); }
            if (expr.op()==Op.NUMBER_BETWEEN && (!Set.of("partySize","voucherCount").contains(expr.slot())
                || new BigDecimal(expr.values().getFirst()).compareTo(new BigDecimal(expr.values().getLast()))>0)) throw new IllegalArgumentException("Invalid numeric range");
        }
    }
    public Outcome evaluate(PolicyRules rules, Map<String,String> facts) {
        validate(rules);
        var ordered = rules.exceptions().stream().sorted(Comparator.comparingInt(ExceptionRule::priority).reversed()).toList();
        for (int i=0; i<ordered.size();) {
            int priority=ordered.get(i).priority();
            Set<Decision> matches = new HashSet<>(); Set<Decision> possible = new HashSet<>();
            Set<String> missing=new TreeSet<>(); List<String> ids=new ArrayList<>();
            while (i<ordered.size() && ordered.get(i).priority()==priority) {
                var rule=ordered.get(i++); var result=evaluate(rule.when(),facts);
                if (result.truth()==Truth.TRUE) { matches.add(rule.decision()); ids.add(rule.id()); }
                if (result.truth()==Truth.UNKNOWN) { possible.add(rule.decision()); missing.addAll(result.missing()); }
            }
            if (matches.size()>1) return new Outcome(Decision.UNKNOWN,Set.of(),"EXCEPTION_CONFLICT",List.copyOf(ids));
            if (!matches.isEmpty()) {
                Decision decision=matches.iterator().next(); possible.remove(decision);
                if (possible.isEmpty()) return new Outcome(decision,Set.of(),"EXPLICIT_EXCEPTION",List.copyOf(ids));
            }
            if (!possible.isEmpty()) return new Outcome(Decision.UNKNOWN,Set.copyOf(missing),"EXCEPTION_CONDITIONS_MISSING",List.of());
        }
        var result=evaluate(rules.eligibility(),facts);
        if (result.truth()==Truth.FALSE) return new Outcome(Decision.NOT_ALLOWED,Set.of(),"REQUIRED_CONDITION_NOT_MET",List.of());
        if (result.truth()==Truth.UNKNOWN) return new Outcome(Decision.UNKNOWN,result.missing(),"CONDITIONS_MISSING",List.of());
        if (!rules.complete()) return new Outcome(Decision.UNKNOWN,Set.of(),"POLICY_INCOMPLETE",List.of());
        return new Outcome(Decision.ALLOWED,Set.of(),"ALL_REVIEWED_CONDITIONS_MET",List.of());
    }
    private Evaluation evaluate(Expr expr, Map<String,String> facts) {
        if (expr.op()==Op.ALL || expr.op()==Op.ANY) {
            var values=expr.args().stream().map(child -> evaluate(child,facts)).toList();
            if (expr.op()==Op.ALL && values.stream().anyMatch(e -> e.truth()==Truth.FALSE)) return known(false);
            if (expr.op()==Op.ANY && values.stream().anyMatch(e -> e.truth()==Truth.TRUE)) return known(true);
            Set<String> missing=new TreeSet<>(); values.forEach(e -> missing.addAll(e.missing()));
            if (values.stream().anyMatch(e -> e.truth()==Truth.UNKNOWN)) return new Evaluation(Truth.UNKNOWN,Set.copyOf(missing));
            return known(expr.op()==Op.ALL);
        }
        if (expr.op()==Op.NOT) {
            var child=evaluate(expr.args().getFirst(),facts);
            return child.truth()==Truth.UNKNOWN ? child : known(child.truth()==Truth.FALSE);
        }
        String value=facts.get(expr.slot());
        if (value==null || value.isBlank() || !validValue(expr.slot(),value)) return new Evaluation(Truth.UNKNOWN,Set.of(expr.slot()));
        try {
            return known(switch(expr.op()) {
                case EQ -> value.equals(expr.values().getFirst());
                case IN -> expr.values().contains(value);
                case DAY_OF_WEEK -> expr.values().contains(Integer.toString(LocalDate.parse(value).getDayOfWeek().getValue()));
                case DATE_BETWEEN -> {
                    LocalDate date=LocalDate.parse(value);
                    yield !date.isBefore(LocalDate.parse(expr.values().getFirst())) && !date.isAfter(LocalDate.parse(expr.values().getLast()));
                }
                case TIME_BETWEEN -> {
                    var time=LocalTime.parse(value); var start=LocalTime.parse(expr.values().getFirst()); var end=LocalTime.parse(expr.values().getLast());
                    // Half-open time windows; an overnight range explicitly crosses midnight.
                    yield start.isBefore(end) ? !time.isBefore(start) && time.isBefore(end) : !time.isBefore(start) || time.isBefore(end);
                }
                case NUMBER_BETWEEN -> new BigDecimal(value).compareTo(new BigDecimal(expr.values().getFirst()))>=0
                    && new BigDecimal(value).compareTo(new BigDecimal(expr.values().getLast()))<=0;
                default -> throw new IllegalArgumentException("Unexpected logical expression");
            });
        } catch (DateTimeException | NumberFormatException invalid) { return new Evaluation(Truth.UNKNOWN,Set.of(expr.slot())); }
    }
    private static Evaluation known(boolean value) { return new Evaluation(value ? Truth.TRUE : Truth.FALSE, Set.of()); }
    private static boolean validValue(String slot,String value) {
        try {
            return switch(slot) {
                case "shopId" -> value.matches("[0-9]{1,20}");
                case "visitDate" -> { LocalDate.parse(value); yield true; }
                case "visitTime" -> { LocalTime.parse(value); yield true; }
                case "partySize","voucherCount" -> value.matches("[0-9]{1,9}");
                case "reservationConfirmed","dineIn","isHoliday" -> value.equals("true") || value.equals("false");
                default -> false;
            };
        } catch (DateTimeException invalid) { return false; }
    }
}
