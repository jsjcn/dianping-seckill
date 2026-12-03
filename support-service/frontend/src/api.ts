import { integratedH5 } from './h5';

export type Actor = { userId: string; role: 'CUSTOMER' | 'AGENT' | 'KNOWLEDGE_EDITOR' | 'KNOWLEDGE_REVIEWER' | 'ADMIN'; shopIds: string[] };
export class ApiError extends Error { constructor(public code: string, message: string, public status: number) { super(message); } }
const storageKey = integratedH5 ? 'token' : 'dianping.support.session';
export const session = { get: () => sessionStorage.getItem(storageKey), set: (token: string) => sessionStorage.setItem(storageKey, token), clear: () => sessionStorage.removeItem(storageKey) };
export async function api<T>(path: string, options: RequestInit = {}): Promise<T> {
  const headers = new Headers(options.headers); headers.set('Content-Type', 'application/json');
  const token = session.get(); if (token) headers.set('Authorization', token);
  const response = await fetch(integratedH5 ? `/support${path}` : path, { ...options, headers, credentials: 'omit' });
  const body = await response.json().catch(() => ({}));
  if (!response.ok) {
    if (response.status === 401 && !path.startsWith('/auth/')) window.dispatchEvent(new Event('session-expired'));
    throw new ApiError(body.code ?? 'REQUEST_FAILED', body.message ?? '请求未完成，请稍后重试。', response.status);
  }
  return body as T;
}
export const post = <T>(path: string, body: unknown) => api<T>(path, { method: 'POST', body: JSON.stringify(body) });
export const problem = (error: unknown) => error instanceof Error ? error.message : '暂时无法完成，请重试。';
export const time = (value: string) => new Date(value).toLocaleString('zh-CN', { hour12: false });
export const roleLabel: Record<Actor['role'], string> = { CUSTOMER: '顾客', AGENT: '客服坐席', KNOWLEDGE_EDITOR: '知识编辑', KNOWLEDGE_REVIEWER: '知识审核', ADMIN: '管理员' };
export const statusLabel: Record<string, string> = { BOT: '智能客服', WAITING_HUMAN: '等待人工接入', HUMAN: '人工服务中', OPEN: '待领取', ASSIGNED: '处理中', WAITING_USER: '等待用户补充', RESOLVED: '已解决', UNPAID: '未支付', PAID: '已支付', USED: '已使用', CANCELLED: '已取消', REFUND_PENDING: '退款处理中', REFUNDED: '已退款', PROCESSING: '创建处理中', FAILED: '失败', UNKNOWN: '结果待核实', PROPOSED: '待你确认', QUEUED: '已确认，等待执行', EXECUTING: '正在执行', SUCCEEDED: '取消成功', REJECTED: '业务已拒绝', NEEDS_REVIEW: '人工核查中', DRAFT: '草稿', IN_REVIEW: '待审核', PUBLISHED: '已发布', WITHDRAWN: '已撤回', READY: '已同步', PENDING: '待同步', SYNCING: '同步中', NEW: '尚未发布', NOT_QUEUED: '等待同步检查', CONFLICT: '版本冲突' };

