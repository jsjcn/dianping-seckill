package com.hmdp.support.conversation;

import com.hmdp.support.agent.AgentPlan;
import com.hmdp.support.common.SupportException;
import org.springframework.stereotype.Component;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

@Component
public class StateReducer {
    private final Clock clock;
    private static final Set<String> POLICY_SLOTS=Set.of("shopId","shopName","voucherId","voucherName","visitDate","visitTime","partySize","reservationConfirmed","dineIn","isHoliday","voucherCount");
    public StateReducer(Clock clock) { this.clock=clock; }
    public TaskState applyUserUpdates(TaskState state,AgentPlan plan,String messageId,String latestMessage) {
        if(state.stage()==TaskState.Stage.CLOSED) throw SupportException.conflict("TASK_CLOSED","该任务已经关闭");
        Map<String,TaskState.Fact> slots=new HashMap<>(state.slots());
        Set<String> changed=new HashSet<>();
        Set<String> supplied=new HashSet<>();
        for(var update:plan.slotUpdates()) {
            if(!latestMessage.contains(update.sourceQuote())) throw SupportException.conflict("UNGROUNDED_SLOT","模型提取的信息没有本轮用户原文依据");
            String value=normalize(update);
            // Check the whole user message: a model could quote only the digits and omit
            // the explicit invoice label. This catches labelled conflicts, not all ambiguity.
            if(update.name().equals("orderId") && labelledId(latestMessage,"invoice|bill|发票|账单",value)
                && !labelledId(latestMessage,"order|订单",value))
                throw SupportException.conflict("ENTITY_KIND_MISMATCH","发票或账单编号不能用作订单编号，请提供订单号");
            supplied.add(update.name());
            if(!Objects.equals(state.value(update.name()),value)) changed.add(update.name());
            slots.put(update.name(),new TaskState.Fact(value,TaskState.Source.USER_STATEMENT,messageId,update.sourceQuote(),clock.instant()));
        }
        boolean orderChanged=changed.contains("orderId");
        boolean voucherChanged=changed.contains("voucherId") || changed.contains("voucherName");
        boolean shopChanged=changed.contains("shopId") || changed.contains("shopName");
        boolean intentChanged=state.intent()!=plan.intent();
        if(orderChanged) {
            removeUnlessSupplied(slots,supplied,"voucherId","voucherName","shopId","shopName");
        }
        if(voucherChanged) removeUnlessSupplied(slots,supplied,"orderId","shopId","shopName");
        if(shopChanged) removeUnlessSupplied(slots,supplied,"orderId","voucherId","voucherName");
        if(changed.contains("shopName")) removeUnlessSupplied(slots,supplied,"shopId");
        if(changed.contains("voucherName")) removeUnlessSupplied(slots,supplied,"voucherId");
        if(changed.contains("shopId")) removeUnlessSupplied(slots,supplied,"shopName");
        if(changed.contains("voucherId")) removeUnlessSupplied(slots,supplied,"voucherName");
        if(plan.intent()!=AgentPlan.Intent.KNOWLEDGE_QUERY) slots.remove("faqQuestion");
        boolean entityChanged=orderChanged || voucherChanged || shopChanged;
        boolean invalidatePolicy=intentChanged || orderChanged || changed.stream().anyMatch(POLICY_SLOTS::contains);
        boolean invalidateOperation=intentChanged || entityChanged || changed.contains("desiredResolution");
        var missing=plan.missingSlots().stream().filter(key -> !slots.containsKey(key)).distinct().toList();
        return new TaskState(state.taskId(),plan.intent(),TaskState.Stage.COLLECTING,slots,
            invalidatePolicy ? List.of() : state.evidence(), entityChanged ? Map.of() : state.verifiedOrder(),
            entityChanged ? Map.of() : state.verifiedVoucher(),
            invalidateOperation ? null : state.pendingOperationId(),missing,List.of(),state.revision()+1);
    }
    private static void removeUnlessSupplied(Map<String,TaskState.Fact> slots,Set<String> supplied,String... names) {
        for(String name:names) if(!supplied.contains(name)) slots.remove(name);
    }
    private static boolean labelledId(String message,String labels,String value) {
        return Pattern.compile("(?iu)(?:"+labels+")[^0-9\\r\\n]{0,24}"+Pattern.quote(value)+"(?![0-9])").matcher(message).find();
    }
    private String normalize(AgentPlan.SlotUpdate slot) {
        String value=slot.value().strip(), quote=slot.sourceQuote();
        switch(slot.name()) {
            case "shopId","voucherId","orderId","partySize","voucherCount" -> {
                if(!value.matches("[0-9]{1,20}") || !Pattern.compile("(?<![0-9])"+Pattern.quote(value)+"(?![0-9])").matcher(quote).find())
                    throw unsupported();
            }
            case "visitDate" -> {
                LocalDate proposed;
                try { proposed=LocalDate.parse(value); } catch(DateTimeException invalid) { throw unsupported(); }
                LocalDate today=LocalDate.now(clock.withZone(ZoneId.of("Asia/Shanghai")));
                LocalDate resolved=null;
                if(quote.contains(value)) resolved=proposed;
                else if(quote.contains("后天")) resolved=today.plusDays(2);
                else if(quote.contains("明天")) resolved=today.plusDays(1);
                else if(quote.contains("今天")) resolved=today;
                if(!proposed.equals(resolved)) throw unsupported();
            }
            case "visitTime" -> {
                try { LocalTime.parse(value); } catch(DateTimeException invalid) { throw unsupported(); }
                // Ambiguous phrases such as '晚上' do not authorize an invented exact time.
                if(!quote.contains(value) && !LocalTime.parse(value).equals(chineseTime(quote))) throw unsupported();
            }
            case "reservationConfirmed","dineIn","isHoliday" -> {
                if(!value.equals("true") && !value.equals("false")) throw unsupported();
                if(slot.name().equals("isHoliday")) throw SupportException.conflict("CALENDAR_REQUIRES_VERIFICATION","节假日需要权威日历校验，不能由模型自行补全");
                boolean positive=slot.name().equals("reservationConfirmed") ? quote.matches(".*(已预约|已经预约|预约好了|订好了).*") : quote.matches(".*(堂食|店里吃|到店吃).*");
                boolean negative=slot.name().equals("reservationConfirmed") ? quote.matches(".*(没预约|没有预约|还未预约|未预约).*") : quote.matches(".*(外卖|带走|不堂食).*");
                if(value.equals("true") ? !positive || negative : !negative) throw unsupported();
            }
            default -> { if(value.isBlank() || !quote.contains(value)) throw unsupported(); }
        }
        return value;
    }
    private static SupportException unsupported() { return SupportException.conflict("SLOT_NEEDS_CLARIFICATION","这项信息需要用户进一步确认"); }
    private static LocalTime chineseTime(String quote) {
        var match=Pattern.compile("(上午|下午|晚上|中午|凌晨|早上|傍晚)?([零〇一二三四五六七八九十两0-9]{1,3})[点时](半|一刻|三刻|[0-9]{1,2}分?)?").matcher(quote);
        if(!match.find()) return null;
        int hour=number(match.group(2)),minute=0;
        String period=Objects.toString(match.group(1),""),part=Objects.toString(match.group(3),"");
        if(Set.of("下午","晚上","傍晚").contains(period) && hour<12) hour+=12;
        if(period.equals("凌晨") && hour==12) hour=0;
        if(part.equals("半")) minute=30; else if(part.equals("一刻")) minute=15; else if(part.equals("三刻")) minute=45;
        else if(!part.isEmpty()) minute=Integer.parseInt(part.replace("分",""));
        try { return LocalTime.of(hour,minute); } catch(DateTimeException invalid) { return null; }
    }
    private static int number(String text) {
        if(text.matches("[0-9]+")) return Integer.parseInt(text);
        if(text.equals("两")) return 2;
        if(text.equals("十")) return 10;
        if(text.contains("十")) { String[] parts=text.split("十",-1); return (parts[0].isEmpty()?1:number(parts[0]))*10+(parts[1].isEmpty()?0:number(parts[1])); }
        return "零一二三四五六七八九".indexOf(text.replace('〇','零'));
    }
}
