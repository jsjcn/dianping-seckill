import type { Reply } from './types';

export type QuickReply = { label: string; text: string };
export const commonReplies: QuickReply[] = [
  { label: '我的订单', text: '查看我的订单' },
  { label: '用券规则', text: '我想咨询优惠券使用规则' },
  { label: '售后咨询', text: '我遇到了售后问题' },
  { label: '转人工', text: '我需要转人工客服' },
];
const slotReplies: Record<string, QuickReply[]> = {
  reservationConfirmed: [{ label: '已预约', text: '我已经预约' }, { label: '尚未预约', text: '我还没有预约' }],
  dineIn: [{ label: '到店堂食', text: '我是到店堂食' }, { label: '打包外带', text: '我需要打包带走，不堂食' }],
  partySize: [{ label: '2人用餐', text: '我们是2人用餐' }, { label: '4人用餐', text: '我们是4人用餐' }],
  voucherCount: [{ label: '使用1张券', text: '我计划使用1张优惠券' }, { label: '使用2张券', text: '我计划使用2张优惠券' }],
  visitDate: [{ label: '今天', text: '我计划今天到店使用' }, { label: '明天', text: '我计划明天到店使用' }],
  visitTime: [{ label: '中午12点', text: '我计划中午12点到店' }, { label: '晚上6点', text: '我计划晚上6点到店' }],
  orderId: [{ label: '选择我的订单', text: '查看我的订单' }],
};
export function followUpReplies(reply: Reply): QuickReply[] {
  if (reply.operation || reply.caseId) return [];
  for (const slot of reply.missingSlots ?? []) {
    if (slotReplies[slot]) return slotReplies[slot];
  }
  if (reply.order?.orderId) {
    const actions = [{ label: '这笔订单的售后', text: `我想咨询订单${reply.order.orderId}的售后问题` }];
    if (reply.order.status === 'UNPAID') actions.unshift({ label: '申请取消订单', text: `我想取消订单${reply.order.orderId}` });
    return actions;
  }
  if (reply.kind === 'POLICY_REFERENCE' || reply.kind === 'POLICY_ANSWER') return [
    { label: '帮我核实能否使用', text: '请帮我核实这张优惠券能否使用' },
    { label: '查看我的订单', text: '查看我的订单' },
  ];
  return [];
}
