package com.hmdp.support.policy;

import java.util.List;

/** Reviewed business data, not executable expressions supplied by the language model. */
public record PolicyRules(boolean complete, Expr eligibility, List<ExceptionRule> exceptions) {
    public enum Op { ALL, ANY, NOT, EQ, IN, DATE_BETWEEN, TIME_BETWEEN, NUMBER_BETWEEN, DAY_OF_WEEK }
    public enum Decision { ALLOWED, NOT_ALLOWED, UNKNOWN }
    public record Expr(Op op, String slot, List<String> values, List<Expr> args) {}
    public record ExceptionRule(String id, int priority, String explanation, Expr when, Decision decision) {}
}
