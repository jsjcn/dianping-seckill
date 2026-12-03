import { useState } from 'react';
import type { FormEvent } from 'react';
import { post, problem, statusLabel, time } from './api';
import type { Actor } from './api';
import { useResource } from './hooks';
import type { BusinessItem, CaseItem } from './types';
import { BusinessCard } from './Chat';

type Detail = { case: CaseItem; messages: { id: string; role: string; content: string }[]; events: { id?: string; kind: string; content: string; created_at: string }[] };
const reasons: Record<string, string> = { FAQ_COVERAGE_MISSING: '服务资料不足', FAQ_SOURCE_CHANGED: '服务资料已变化，待重新核实', AFTERSALES_INTAKE: '售后受理', USER_REQUESTED_HANDOFF: '用户申请人工协助', POLICY_COVERAGE_MISSING: '适用规则资料不足', POLICY_INCOMPLETE: '政策信息待补全', PURCHASE_POLICY_MISSING: '购买时规则记录缺失', OPERATION_RESULT_UNKNOWN: '业务操作结果待核实', LLM_RATE_LIMITED: '智能服务繁忙，转人工继续', LLM_TIMEOUT: '智能服务未及时响应', TURN_RECOVERY_BUDGET_EXHAUSTED: '处理中断后转人工恢复', HOLIDAY_CALENDAR_REQUIRES_VERIFICATION: '节假日适用规则待核实' };
export function Cases({ actor, customerView = false }: { actor: Actor; customerView?: boolean }) {
  const workbench = !customerView && (actor.role === 'ADMIN' || actor.role === 'AGENT');
  const resource = useResource<CaseItem[]>(`/api/cases?workbench=${workbench}`, 4000); const [selected, setSelected] = useState<string>(); const [filter, setFilter] = useState('active');
  const items = (resource.data ?? []).filter(item => filter === 'all' || (filter === 'resolved' ? item.status === 'RESOLVED' : item.status !== 'RESOLVED'));
  return <section className="page-wrap"><div className="page-heading"><div><span className="eyebrow">{workbench ? 'HUMAN SUPPORT' : 'YOUR SERVICE REQUESTS'}</span><h1>{workbench ? '坐席工作台' : '我的工单'}</h1><p className="muted">{workbench ? '接住复杂问题，带着已核实的依据继续处理。' : '查看人工处理进度，继续补充需要说明的情况。'}</p></div><div className="metric"><strong>{resource.data?.filter(item => item.status !== 'RESOLVED').length ?? 0}</strong><span>待处理工单</span></div></div>
    {resource.error && <div className="notice error" role="alert">{resource.error}<button onClick={resource.reload}>重试</button></div>}
    <div className="workbench-grid"><aside className="queue-panel"><div className="tabs" role="group" aria-label="筛选工单"><button className={filter === 'active' ? 'selected' : ''} onClick={() => setFilter('active')}>进行中</button><button className={filter === 'resolved' ? 'selected' : ''} onClick={() => setFilter('resolved')}>已解决</button><button className={filter === 'all' ? 'selected' : ''} onClick={() => setFilter('all')}>全部</button></div><div className="case-list">{items.map(item => <button className={`case-item ${selected === item.id ? 'selected' : ''}`} key={item.id} onClick={() => setSelected(item.id)}><div><span className={`pill ${item.status === 'OPEN' ? 'amber' : ''}`}>{statusLabel[item.status]}</span><small>#{item.id.slice(-6)}</small></div><h3>{reasons[item.reasonCode] ?? '服务问题待核实'}</h3><p>{item.userStatement}</p><footer><span>{item.shopId ? `门店 #${item.shopId}` : '平台协助'}</span><time>{time(item.updatedAt)}</time></footer></button>)}{!items.length && <div className="empty-state"><span>✓</span><h3>这里暂时没有工单</h3><p>{workbench ? '新的工单到达后会出现在这里。' : '需要人工协助时，可以在智能客服中说明。'}</p></div>}</div></aside>
      {selected ? <CaseDetail key={selected} id={selected} actor={actor} customerView={customerView} onChange={resource.reload} /> : <div className="panel empty-detail"><div className="empty-icon">▤</div><h2>选择一张工单</h2><p>查看问题说明、核实资料和处理记录。</p></div>}
    </div>
  </section>;
}
function CaseDetail({ id, actor, onChange, customerView }: { id: string; actor: Actor; onChange: () => void; customerView: boolean }) {
  const resource = useResource<Detail>(`/api/cases/${id}`, 2500); const [text, setText] = useState(''); const [resolve, setResolve] = useState(false); const [busy, setBusy] = useState(false); const [error, setError] = useState('');
  const pending = useState(() => ({ id: '', text: '', resolve: false, version: 0 }))[0];
  const item = resource.data?.case; const staff = !customerView && (actor.role === 'ADMIN' || actor.role === 'AGENT');
  async function claim() { if (!item) return; setBusy(true); setError(''); try { await post(`/api/cases/${id}/claim`, { expectedVersion: item.version }); resource.reload(); onChange(); } catch (failure) { setError(problem(failure)); resource.reload(); } finally { setBusy(false); } }
  async function reply(event: FormEvent) {
    event.preventDefault(); if (!item || !text.trim()) return; setBusy(true); setError('');
    if (!pending.id || pending.text !== text || pending.resolve !== resolve) Object.assign(pending, { id: crypto.randomUUID(), text, resolve, version: item.version });
    try { await post(`/api/cases/${id}/${staff ? 'replies' : 'messages'}`, { expectedVersion: pending.version, messageId: pending.id, text: pending.text, resolve: staff && pending.resolve }); pending.id = ''; setText(''); setResolve(false); resource.reload(); onChange(); }
    catch (failure) { setError(problem(failure)); if (failure instanceof Error && 'status' in failure && (failure as { status: number }).status === 409) pending.id = ''; resource.reload(); } finally { setBusy(false); }
  }
  if (!item) return <div className="panel empty-detail">{resource.error || '正在读取工单…'}</div>;
  const facts = item.verifiedFacts; const order = facts.order as BusinessItem | undefined; const voucher = facts.voucher as BusinessItem | undefined;
  const canReply = item.status !== 'RESOLVED' && (!staff || item.assigneeId === actor.userId);
  return <section className="panel case-detail"><header className="detail-heading"><div><span className="eyebrow">工单 #{item.id.slice(-6)}</span><h2>{reasons[item.reasonCode] ?? '服务问题待核实'}</h2><div className="detail-tags"><span className="pill">{statusLabel[item.status]}</span><span className="muted small">{item.shopId ? `门店 #${item.shopId}` : '平台协助'} · {item.assigneeId ? `坐席 ${item.assigneeId}` : '尚未领取'}</span></div></div>{staff && !item.assigneeId && item.status !== 'RESOLVED' && <button className="primary" disabled={busy} onClick={claim}>领取并接管</button>}</header>
    <div className="case-facts"><section><h3>问题说明</h3><blockquote>{item.userStatement}</blockquote><small className="muted">用户提供的说明，尚未单独核实的部分不作为业务事实。</small></section><section><h3>已核实的信息</h3>{order?.orderId && <BusinessCard item={order} historical/>} {(voucher?.voucherId || voucher?.shopId) && <BusinessCard item={voucher} historical/>} {!order?.orderId && !voucher?.voucherId && !voucher?.shopId && <p className="muted">暂无完整业务查询结果，需要继续核实。</p>}{item.reasonCode === 'OPERATION_RESULT_UNKNOWN' && <div className="notice warning">原取消操作尚无最终收据，请先对账，避免重复提交业务操作。</div>}{item.missingSlots.length > 0 && <p className="hint">仍有 {item.missingSlots.length} 项条件待补充。</p>}</section></div>
    <section className="case-discussion"><h3>沟通记录</h3>{resource.data?.messages.map(message => <div className={`discussion-message ${message.role === 'USER' ? 'from-user' : ''}`} key={message.id}><b>{message.role === 'USER' ? '用户补充' : message.role === 'HUMAN' ? '人工客服' : '处理记录'}</b><p>{message.content}</p></div>)}</section>
    {staff && item.shopId && (actor.role === 'ADMIN' || item.assigneeId === actor.userId) && <KnowledgeSuggestion item={item} reload={resource.reload} />}
    {(error || resource.error) && <p className="notice error" role="alert">{error || resource.error}</p>}
    {canReply ? <form className="case-reply" onSubmit={reply}><label htmlFor="case-reply">{staff ? '回复用户' : '补充说明'}</label><textarea id="case-reply" required rows={3} maxLength={4000} placeholder={staff ? '说明已核实的情况和接下来如何处理…' : '补充问题经过或需要说明的情况…'} value={text} onChange={event => setText(event.target.value)} /><div className="form-actions">{staff ? <label className="checkbox"><input type="checkbox" checked={resolve} onChange={event => setResolve(event.target.checked)}/>本次回复后标记已解决</label> : <span className="hint">补充内容会发送给处理此工单的坐席</span>}<button className="primary" disabled={busy}>{busy ? '正在提交…' : staff ? '发送人工回复' : '提交补充'}</button></div></form> : <p className="closed-note">{item.status === 'RESOLVED' ? '此工单已解决。如有新的问题，可以新建咨询。' : '领取工单后可以回复用户。'}</p>}
  </section>;
}

function KnowledgeSuggestion({ item, reload }: { item: CaseItem; reload: () => void }) {
  const [question, setQuestion] = useState(''); const [busy, setBusy] = useState(false); const [error, setError] = useState(''); const [sent, setSent] = useState(false);
  async function suggest() { setBusy(true); setError(''); try { await post(`/api/cases/${item.id}/knowledge-gap`, { expectedVersion: item.version, question }); setSent(true); reload(); } catch (failure) { setError(problem(failure)); reload(); } finally { setBusy(false); } }
  return <details className="review-actions"><summary>把这次问题转为知识改进</summary><p className="hint">描述需要补充或纠正的通用业务问题，请勿包含用户联系方式。建议由知识编辑整理，独立审核后再验证。</p><label htmlFor="knowledge-suggestion">需要改进的业务问题</label><textarea id="knowledge-suggestion" rows={2} maxLength={1500} value={question} onChange={event => { setQuestion(event.target.value); setSent(false); }} placeholder="例如：这家门店是否允许携带宠物，具体有什么限制？"/><button className="secondary" disabled={busy || sent || !question.trim()} onClick={suggest}>{sent ? '已加入知识改进' : busy ? '正在记录…' : '提交改进建议'}</button>{error && <p className="inline-error" role="alert">{error}</p>}</details>;
}
