import { useState } from 'react';
import { post, problem, time } from './api';
import type { Actor } from './api';
import { useResource } from './hooks';
import type { BusinessItem } from './types';

type Gap = { id: string; shopId: string; voucherId: string | null; kind: 'FAQ' | 'POLICY'; question: string; reasonCode: string; occurrences: number; status: string; linkedDocumentId: string | null; regressionQuery: string | null; conditions: Record<string, string>; expectedResult: string | null; lastResult: { passed: boolean; actual?: string; expected?: string; reason?: string } | null; version: number; updatedAt: string };
type Document = { id: string; title: string; version: number; status: string; authorId: string; voucherId: string | null; topic: string };
const labels: Record<string, string> = { OPEN: '待补充依据', DRAFT_LINKED: '已关联修订', REGRESSION_FAILED: '回归未通过', RESOLVED: '已验证解决' };
const decisions: Record<string, string> = { ALLOWED: '符合使用要求', NOT_ALLOWED: '不符合使用要求', UNKNOWN: '仍需核实' };

export function KnowledgeGaps({ actor, openKnowledge }: { actor: Actor; openKnowledge: (shop: string) => void }) {
  const catalog = useResource<BusinessItem[]>('/api/catalog/shops');
  const [shop, setShop] = useState(actor.shopIds.find(id => id !== 'PLATFORM') ?? '1');
  const gaps = useResource<Gap[]>(`/api/knowledge-gaps?shopId=${encodeURIComponent(shop)}`, 5000);
  const [selected, setSelected] = useState<string>();
  const item = gaps.data?.find(row => row.id === selected);
  const canEdit = ['ADMIN', 'KNOWLEDGE_EDITOR'].includes(actor.role);
  return <section className="page-wrap">
    <div className="page-heading"><div><span className="eyebrow">KNOWLEDGE IMPROVEMENT</span><h1>知识改进</h1><p className="muted">从未解决的问题出发，补充依据，独立审核，再验证原问题。</p></div>{canEdit && <button className="primary" onClick={() => openKnowledge(shop)}>去编写修订草稿 →</button>}</div>
    <div className="scope-bar"><label htmlFor="gap-shop">所属门店</label><select id="gap-shop" value={shop} onChange={event => { setShop(event.target.value); setSelected(undefined); }}>{catalog.data?.filter(row => actor.role === 'ADMIN' || actor.shopIds.includes(row.shopId!)).map(row => <option key={row.shopId} value={row.shopId}>{row.shopName} · #{row.shopId}</option>)}{actor.shopIds.includes('PLATFORM') && <option value="PLATFORM">平台公共知识</option>}</select></div>
    {gaps.error && <p className="notice error" role="alert">{gaps.error}<button onClick={gaps.reload}>重新加载</button></p>}
    <div className="workbench-grid"><aside className="queue-panel"><div className="case-list">{gaps.data?.map(row => <button key={row.id} className={`case-item ${selected === row.id ? 'selected' : ''}`} onClick={() => setSelected(row.id)}><div><span className="pill">{labels[row.status] ?? row.status}</span><small>{row.occurrences} 次反馈</small></div><h3>{row.question}</h3><footer><span>{row.kind === 'POLICY' ? '优惠券规则' : '服务知识'}</span><time>{time(row.updatedAt)}</time></footer></button>)}{gaps.data?.length === 0 && <div className="empty-state"><span>✓</span><h3>暂无知识缺口</h3><p>无法充分回答的问题和坐席提出的改进会记录在这里。</p></div>}</div></aside>
      {item ? <GapDetail key={item.id} item={item} actor={actor} reload={gaps.reload} /> : <div className="panel empty-detail"><h2>选择一个待改进的问题</h2><p>关联修订并验证，避免只修改文档却没有解决原问题。</p><div className="workflow-strip"><span>发现缺口</span><i>→</i><span>审核修订</span><i>→</i><span>验证原问题</span></div></div>}
    </div>
  </section>;
}

function GapDetail({ item, actor, reload }: { item: Gap; actor: Actor; reload: () => void }) {
  const docs = useResource<{ document: Document }[]>(`/api/knowledge?shopId=${encodeURIComponent(item.shopId)}`, 5000);
  const [documentId, setDocumentId] = useState(''); const [query, setQuery] = useState(item.regressionQuery ?? item.question);
  const [conditions, setConditions] = useState(item.conditions); const [expected, setExpected] = useState(item.expectedResult ?? 'ALLOWED');
  const [busy, setBusy] = useState(false); const [error, setError] = useState('');
  const canEdit = ['ADMIN', 'KNOWLEDGE_EDITOR'].includes(actor.role); const canReview = ['ADMIN', 'KNOWLEDGE_REVIEWER'].includes(actor.role);
  const linked = docs.data?.find(row => row.document.id === item.linkedDocumentId)?.document;
  const drafts = docs.data?.map(row => row.document).filter(doc => doc.status === 'DRAFT' && doc.authorId === actor.userId && (!doc.voucherId || doc.voucherId === item.voucherId) && (item.kind === 'POLICY' ? doc.topic === 'COUPON_POLICY' : doc.topic !== 'COUPON_POLICY'));
  const update = (key: string, value: string) => setConditions(current => { const next = { ...current }; if (value) next[key] = value; else delete next[key]; return next; });
  async function link() { setBusy(true); setError(''); try { await post(`/api/knowledge-gaps/${item.id}/link`, { expectedVersion: item.version, documentId, regressionQuery: query, conditions: item.kind === 'POLICY' ? conditions : {}, expectedResult: item.kind === 'FAQ' ? 'SUPPORTED' : expected }); reload(); } catch (failure) { setError(problem(failure)); reload(); } finally { setBusy(false); } }
  async function verify() { setBusy(true); setError(''); try { await post(`/api/knowledge-gaps/${item.id}/verify`, { expectedVersion: item.version }); reload(); } catch (failure) { setError(problem(failure)); reload(); } finally { setBusy(false); } }
  return <article className="panel document-detail"><span className="eyebrow">问题 → 修订 → 回归</span><h2>{item.question}</h2><span className="pill">{labels[item.status]}</span><p className="muted">同类问题已记录 {item.occurrences} 次。常见手机号、邮箱和订单编号已隐藏；修订中请只保留必要的业务信息。</p>
    {linked && <div className="soft-card"><b>关联修订：{linked.title} · v{linked.version}</b><p>{linked.status === 'PUBLISHED' ? '修订已发布，可由独立审核人验证原问题。' : '请在知识管理中提交草稿，并由另一位审核人发布。'}</p></div>}
    {item.lastResult && <div className={`notice ${item.lastResult.passed ? '' : 'warning'}`}><b>{item.lastResult.passed ? '原问题回归已通过' : '原问题仍未通过验证'}</b><p>{item.kind === 'POLICY' ? `预期：${decisions[item.lastResult.expected ?? 'UNKNOWN']}；实际：${decisions[item.lastResult.actual ?? 'UNKNOWN']}` : item.lastResult.passed ? '修订资料已进入回答依据，问题覆盖检查通过。' : '修订尚未充分支持原问题，需要继续核实资料或检索。'}</p></div>}
    {canEdit && item.status !== 'RESOLVED' && <section className="review-actions"><h3>关联修订与测试问题</h3><label htmlFor="gap-draft">你编写的修订草稿</label><select id="gap-draft" value={documentId} onChange={event => setDocumentId(event.target.value)}><option value="">选择尚未提交的草稿</option>{drafts?.map(doc => <option key={doc.id} value={doc.id}>{doc.title} · v{doc.version}</option>)}</select><label htmlFor="gap-query">修订后必须能回答的问题</label><textarea id="gap-query" rows={3} maxLength={1500} value={query} onChange={event => setQuery(event.target.value)} />
      {item.kind === 'POLICY' && <><div className="form-grid"><div><label htmlFor="gap-date">到店日期</label><input id="gap-date" type="date" value={conditions.visitDate ?? ''} onChange={event => update('visitDate', event.target.value)} /></div><div><label htmlFor="gap-time">到店时间</label><input id="gap-time" type="time" value={conditions.visitTime ?? ''} onChange={event => update('visitTime', event.target.value)} /></div></div><div className="form-grid">{([['dineIn', '是否堂食'], ['reservationConfirmed', '是否已预约']] as const).map(([key, title]) => <div key={key}><label htmlFor={`gap-${key}`}>{title}</label><select id={`gap-${key}`} value={conditions[key] ?? ''} onChange={event => update(key, event.target.value)}><option value="">尚未说明</option><option value="true">是</option><option value="false">否</option></select></div>)}</div><label htmlFor="gap-expected">预期结论</label><select id="gap-expected" value={expected} onChange={event => setExpected(event.target.value)}><option value="ALLOWED">符合使用要求</option><option value="NOT_ALLOWED">不符合使用要求</option></select></>}
      <button className="primary" disabled={busy || !documentId || !query.trim()} onClick={link}>关联修订，等待审核</button></section>}
    {canReview && item.linkedDocumentId && item.status !== 'RESOLVED' && <section className="review-actions"><h3>验证原问题</h3><p>{item.regressionQuery}</p><button className="primary" disabled={busy || linked?.status !== 'PUBLISHED' || linked?.authorId === actor.userId} onClick={verify}>{busy ? '正在验证资料与回答…' : '运行回归并核实是否解决'}</button><p className="hint">仅审核通过且回归成功才会标记解决。修订失效或撤回后会重新打开。</p></section>}
    {(error || docs.error) && <p className="notice error" role="alert">{error || docs.error}</p>}
  </article>;
}
