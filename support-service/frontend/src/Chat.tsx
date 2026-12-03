import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { api, post, problem, statusLabel, time } from './api';
import type { Actor } from './api';
import { useResource } from './hooks';
import type { BusinessItem, Conversation, Evidence, Message, Operation, Timeline } from './types';
import type { EntryContext } from './h5';
import { commonReplies, followUpReplies } from './quickReplies';

const intentLabel: Record<string, string> = { GENERAL: '新的服务咨询', KNOWLEDGE_QUERY: '门店服务咨询', COUPON_CONSULTATION: '优惠券使用咨询', ORDER_QUERY: '订单查询', CANCEL_ORDER: '订单取消', AFTERSALES: '售后问题' };
type Memory = { id: string; key: string; value: string; validUntil: string };
export function Chat({ actor, openCases, context, initialDraft = '', mobile = false }: { actor: Actor; openCases: () => void; context?: EntryContext; initialDraft?: string; mobile?: boolean }) {
  const conversations = useResource<Conversation[]>('/api/conversations', 5000); const shops = useResource<BusinessItem[]>('/api/catalog/shops');
  const memories = useResource<{ version: number; items: Memory[] }>('/api/memories');
  const selectionKey = `support.selected.${actor.userId}.${context?.shopId ?? ''}.${context?.voucherId ?? ''}.${context?.orderId ?? ''}`;
  const [selected, setSelected] = useState<string | null>(() => mobile ? sessionStorage.getItem(selectionKey) : null);
  const [history, setHistory] = useState(false);
  const initialCreation = useRef<Promise<Conversation> | null>(null);
  const [shop, setShop] = useState(context?.shopId ?? ''); const [busy, setBusy] = useState(false); const [error, setError] = useState('');
  useEffect(() => { const changed = () => memories.reload(); window.addEventListener('preferences-changed', changed); return () => window.removeEventListener('preferences-changed', changed); }, [memories.reload]);
  useEffect(() => {
    if (mobile || selected || !conversations.data?.length) return;
    setSelected(conversations.data[0].id);
  }, [mobile, selected, conversations.data]);
  function select(id: string) { setSelected(id); setHistory(false); if (mobile) sessionStorage.setItem(selectionKey, id); }
  async function create() { setBusy(true); setError(''); try { const value = await post<Conversation>('/api/conversations', {}); select(value.id); conversations.reload(); } catch (failure) { setError(problem(failure)); } finally { setBusy(false); } }
  useEffect(() => {
    if (!mobile || selected) return;
    let active = true;
    setBusy(true);
    // Share the in-flight request across StrictMode's effect replay.
    initialCreation.current ??= post<Conversation>('/api/conversations', {});
    void initialCreation.current.then(value => {
      if (active) { setBusy(false); setSelected(value.id); sessionStorage.setItem(selectionKey, value.id); conversations.reload(); }
    }).catch(failure => { initialCreation.current = null; if (active) { setBusy(false); setError(problem(failure)); } });
    return () => { active = false; };
  }, [mobile, selected, selectionKey, conversations.reload]);
  const preferred = memories.data?.items.find(item => item.key === 'PREFERRED_SHOP');
  const detailed = memories.data?.items.some(item => item.key === 'RESPONSE_STYLE' && item.value === 'DETAILED') ?? false;
  return <div className="chat-layout"><aside className="conversation-sidebar"><div className="sidebar-heading">{mobile ? <button className="text-button" aria-expanded={history} aria-controls="h5-conversations" onClick={() => setHistory(value => !value)}>历史咨询 {history ? '⌃' : '⌄'}</button> : <span className="eyebrow">你的服务记录</span>}<button className="new-chat" onClick={create} disabled={busy}>＋ 新建咨询</button></div><div id={mobile ? 'h5-conversations' : undefined} className={`conversation-list ${history ? 'expanded' : ''}`}>{conversations.data?.map(item => <button key={item.id} className={`conversation-item ${selected === item.id ? 'selected' : ''}`} onClick={() => select(item.id)}><span className="conversation-symbol">◌</span><span><b>{intentLabel[item.task.intent] ?? '服务咨询'}</b><small>{statusLabel[item.mode] ?? item.mode} · {item.id.slice(-4)}</small></span></button>)}{!conversations.data?.length && <p className="muted small">新建咨询后，可以在这里继续上次的问题。</p>}</div><div className="sidebar-help"><span className="help-symbol">?</span><b>复杂问题，有人接着处理</b><p>人工工单会保留已核实的资料，减少重复说明。</p><button className="text-button" onClick={openCases}>查看我的工单 →</button></div></aside>
    <section className="chat-main"><div className="chat-heading"><div><div className="eyebrow">DIANPING SERVICE</div><h1>有什么可以帮你？</h1></div><span className="service-tag"><span className="dot"/>查证后答复</span></div>{mobile ? <div className="scope-bar h5-scope">{context?.shopId ? <span>{shops.data?.find(item => item.shopId === context.shopId)?.shopName ?? `门店 #${context.shopId}`}</span> : <span>平台客服</span>}{context?.voucherId && <span>优惠券 #{context.voucherId}</span>}{context?.orderId && <span>订单 {context.orderId}</span>}</div> : <div className="scope-bar"><label htmlFor="shop-scope">咨询门店</label><select id="shop-scope" value={shop} onChange={event => setShop(event.target.value)}><option value="">暂未选择，可在对话中说明</option>{shops.data?.map(item => <option key={item.shopId} value={item.shopId}>{item.shopName} · #{item.shopId}</option>)}</select>{preferred && !shop && <button className="text-button" onClick={() => setShop(preferred.value)}>选用已保存的门店 #{preferred.value}</button>}</div>}{(error || conversations.error || shops.error) && <p className="notice error" role="alert">{error || conversations.error || shops.error}<button onClick={() => { conversations.reload(); shops.reload(); }}>重试加载</button></p>}
      {selected ? <ChatThread key={selected} id={selected} actor={actor} shop={shop} context={context} mobile={mobile} initialDraft={initialDraft} detailed={detailed} onChange={conversations.reload} openCases={openCases} /> : <div className="empty-chat"><div className="assistant-emblem">点</div><h2>有什么可以帮你？</h2><p>咨询用券条件、查看订单，或说明遇到的售后问题。</p><button className="primary" onClick={create} disabled={busy}>{busy ? '正在连接…' : '开始咨询 →'}</button></div>}
    </section>
    <aside className="context-sidebar"><span className="eyebrow">服务说明</span><h3>每一步都看得见</h3><div className="assurance"><span>✓</span><div><b>规则有出处</b><p>回答中的政策可以展开查看原文与版本。</p></div></div><div className="assurance"><span>↗</span><div><b>操作先确认</b><p>取消订单前，先展示本人订单和待执行内容。</p></div></div><div className="assurance"><span>◷</span><div><b>进度可追踪</b><p>结果未确认时持续核实，复杂情况进入人工工单。</p></div></div><div className="soft-card"><b>一个小提示</b><p>准备好优惠券编号或订单号，可以更快定位问题。</p></div></aside>
  </div>;
}
function ChatThread({ id, actor, shop, context, mobile, initialDraft, detailed, onChange, openCases }: { id: string; actor: Actor; shop: string; context?: EntryContext; mobile: boolean; initialDraft: string; detailed: boolean; onChange: () => void; openCases: () => void }) {
  const timeline = useResource<Timeline>(`/api/conversations/${id}`, 1800); const [draft, setDraft] = useState(initialDraft || (context?.orderId ? `查询订单${context.orderId}` : '')); const [busy, setBusy] = useState(false); const [error, setError] = useState('');
  type Pending = { messageId: string; content: string; expectedVersion: number };
  const storage = `support.pending.${actor.userId}.${id}`;
  const [pending, setPending] = useState<Pending | null>(() => { try { return JSON.parse(sessionStorage.getItem(storage) ?? 'null'); } catch { return null; } });
  const bottom = useRef<HTMLDivElement>(null); const length = timeline.data?.messages.length ?? 0;
  useEffect(() => { bottom.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' }); }, [length]);
  async function send(text = draft) {
    if (!timeline.data || busy || (!pending && !text.trim())) return;
    const scope = mobile ? (timeline.data.messages.length === 0 ? [context?.shopId && `门店${context.shopId}`, context?.voucherId && `优惠券${context.voucherId}`, context?.orderId && `订单${context.orderId}`].filter(Boolean).join('，') : '') : (shop ? `门店${shop}` : '');
    const payload = pending ?? { messageId: crypto.randomUUID(), content: scope ? `${scope}：${text.trim()}` : text.trim(), expectedVersion: timeline.data.conversation.version };
    if (payload.content.length > 4000) { setError('消息过长，请拆分成两个问题。'); return; }
    setPending(payload); sessionStorage.setItem(storage, JSON.stringify(payload)); setBusy(true); setError('');
    try { await post(`/api/conversations/${id}/messages`, payload); sessionStorage.removeItem(storage); setPending(null); setDraft(''); timeline.reload(); onChange(); }
    catch (failure) {
      setError(problem(failure));
      if (failure instanceof Error && 'status' in failure && (failure as { status: number }).status === 409) { sessionStorage.removeItem(storage); setPending(null); setDraft(text); timeline.reload(); }
    } finally { setBusy(false); }
  }
  function submit(event: FormEvent) { event.preventDefault(); void send(); }
  const data = timeline.data; const human = data && data.conversation.mode !== 'BOT'; const processing = data?.messages.at(-1)?.role === 'USER' && !human;
  return <><div className={`conversation-mode ${human ? 'human' : ''}`}><span className="dot"/>{data ? statusLabel[data.conversation.mode] : '正在读取会话…'}{human && <button className="text-button" onClick={openCases}>查看工单</button>}</div>
    <div className="messages" aria-live="polite" aria-relevant="additions text">{data?.messages.length === 0 && (mobile ? <article className="message assistant"><div className="message-avatar">点</div><div className="message-body"><div className="message-meta"><b>点评服务助手</b></div><div className="bubble h5-greeting"><p>你好，很高兴为你服务！</p><p>{context?.voucherId ? '你正在咨询这张优惠券，可以查看使用条件，或让我帮你核实。' : '关于优惠券、订单和售后的问题，都可以在这里咨询。'}</p><div className="h5-question-card"><b>你可能想问</b><div className="suggestions"><button disabled={busy || !!pending} onClick={() => send('查看我的订单')}>查看我的订单 <span>›</span></button><button disabled={busy || !!pending} onClick={() => send(context?.voucherId ? '这张优惠券有哪些使用条件？' : shop ? '查看这家门店的优惠券' : '我想咨询优惠券使用规则')}>优惠券怎么用 <span>›</span></button><button disabled={busy || !!pending} onClick={() => send('我遇到了售后问题')}>订单售后问题 <span>›</span></button><button disabled={busy || !!pending} onClick={() => send('我需要转人工客服')}>联系人工客服 <span>›</span></button></div></div></div></div></article> : <div className="welcome"><div className="assistant-emblem">点</div><h2>你好，我是点评服务助手</h2><p>你可以先选一个方向，也可以直接描述问题。</p><div className="suggestions"><button disabled={busy || !!pending} onClick={() => send('查看我的订单')}>◫ 查看我的订单</button><button disabled={busy || !!pending} onClick={() => send(shop ? '查看这家门店的优惠券' : '我想咨询优惠券使用规则')}>◈ 优惠券怎么用</button><button disabled={busy || !!pending} onClick={() => send('我遇到了售后问题')}>♡ 帮我处理售后</button></div></div>)}{data?.messages.map((message, index) => <MessageView key={message.id} message={message} conversation={data.conversation} detailed={detailed} send={send} openCases={openCases} refresh={timeline.reload} mobile={mobile} actionable={!busy && !pending && index === data.messages.length - 1} />)}{processing && <div className="thinking"><span/><span/><span/>正在核对资料和业务记录…</div>}<div ref={bottom}/></div>
    {(error || timeline.error) && <div className="notice error" role="alert">{error || timeline.error}<button onClick={() => pending ? send() : timeline.reload()}>{pending ? '重试并核实发送结果' : '重新加载'}</button></div>}
    {mobile && <div className="h5-shortcuts" aria-label="常用服务">{commonReplies.map(item => <button key={item.label} disabled={busy || !!pending || !data} onClick={() => item.label === '转人工' && human ? openCases() : send(item.label === '用券规则' && context?.voucherId ? `我想咨询优惠券${context.voucherId}的使用规则` : item.text)}>{item.label}</button>)}</div>}
    <form className="composer" onSubmit={submit}>{pending && !busy && <p className="hint">上一条消息的发送结果尚未确认。重试会使用同一消息编号，避免重复处理。</p>}<label className="sr-only" htmlFor="message-input">输入咨询内容</label><textarea id="message-input" value={pending?.content ?? draft} readOnly={!!pending} onChange={event => setDraft(event.target.value)} maxLength={3900} placeholder={human ? '补充说明，人工客服会继续跟进…' : mobile ? '请输入你想咨询的问题…' : '描述你的问题，例如：这张券周末能用吗？'} rows={mobile ? 1 : 2} onKeyDown={event => { if (!mobile && event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) { event.preventDefault(); void send(); } }} /><div className="composer-footer"><small>{mobile ? '发送前请核对订单和用券信息' : 'Enter 发送 · Shift + Enter 换行'}</small><button className="primary" type="submit" disabled={busy || !data || (!pending && !draft.trim())}>{busy ? '正在发送…' : pending ? '重试发送' : '发送'}<span>↑</span></button></div></form>
  </>;
}
function MessageView({ message, conversation, detailed, send, openCases, refresh, mobile, actionable }: { message: Message; conversation: Conversation; detailed: boolean; send: (text: string) => Promise<void>; openCases: () => void; refresh: () => void; mobile: boolean; actionable: boolean }) {
  const reply = message.response ?? {}; const user = message.role === 'USER';
  const actions = mobile && actionable && !user && conversation.mode === 'BOT' ? followUpReplies(reply) : [];
  return <article className={`message ${user ? 'user' : 'assistant'}`}><div className="message-avatar">{user ? '我' : message.role === 'HUMAN' ? '人' : '点'}</div><div className="message-body"><div className="message-meta"><b>{user ? '你' : message.role === 'HUMAN' ? '人工客服' : message.role === 'SYSTEM' ? '处理进度' : '点评服务助手'}</b><time>{new Date(message.createdAt).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })}</time></div><div className="bubble"><p>{message.content}</p>{reply.order && <BusinessCard item={reply.order} historical={!!reply.operation}/>} {reply.items?.map((item, index) => <BusinessCard key={item.orderId ?? item.voucherId ?? item.shopId ?? index} item={item} choose={reply.kind === 'CHOICES' ? () => send(item.orderId ? `订单${item.orderId}` : item.voucherId ? `优惠券${item.voucherId}` : `门店${item.shopId}`) : undefined}/>) }{reply.operation && <OperationCard initial={reply.operation} conversation={conversation} refresh={refresh}/>} {reply.citations?.length ? <EvidenceCards items={reply.citations} detailed={detailed}/> : null}{reply.caseId && <button className="case-link" onClick={openCases}><span>◷ 人工工单已创建</span><b>查看处理进度 →</b></button>}</div>{actions.length > 0 && <div className="h5-reply-options" aria-label="选择下一步">{actions.map(action => <button key={action.label} onClick={() => send(action.text)}>{action.label}</button>)}</div>}</div></article>;
}
export function BusinessCard({ item, choose, historical = false }: { item: BusinessItem; choose?: () => void; historical?: boolean }) {
  return <div className="business-card"><div><b>{item.voucherTitle ?? item.title ?? item.shopName ?? (item.orderId ? '订单信息' : '查询记录')}</b>{item.status && <span className="pill">{historical ? '核实时：' : ''}{statusLabel[item.status] ?? item.status}</span>}</div><dl>{item.orderId && <><dt>订单号</dt><dd className="mono">{item.orderId}</dd></>}{item.voucherId && <><dt>优惠券</dt><dd>#{item.voucherId}</dd></>}{item.shopId && <><dt>所属门店</dt><dd>#{item.shopId}</dd></>}{item.priceCents !== undefined && <><dt>当前售价</dt><dd>¥{(item.priceCents / 100).toFixed(2)}</dd></>}{item.openHours && <><dt>营业时间</dt><dd>{item.openHours}</dd></>}{item.address && <><dt>地址</dt><dd>{item.address}</dd></>}</dl>{choose && <button className="secondary compact" onClick={choose}>选择这条记录 →</button>}</div>;
}
function OperationCard({ initial, conversation, refresh }: { initial: Operation; conversation: Conversation; refresh: () => void }) {
  const operation = useResource<Operation>(`/api/operations/${initial.id}`, 2000); const [busy, setBusy] = useState(false); const [error, setError] = useState(''); const item = operation.data ?? initial;
  const expired = new Date(item.expiresAt).getTime() <= Date.now(); const stale = item.issuedVersion !== conversation.version || conversation.mode !== 'BOT';
  async function confirm() { setBusy(true); setError(''); try { await post(`/api/operations/${item.id}/confirm`, { confirmationToken: item.confirmationToken, expectedVersion: item.issuedVersion }); operation.reload(); refresh(); } catch (failure) { setError(problem(failure)); operation.reload(); } finally { setBusy(false); } }
  return <div className={`operation-card ${item.state === 'SUCCEEDED' ? 'succeeded' : ''}`}><div className="card-title"><span>订单取消</span><strong>{statusLabel[item.state] ?? item.state}</strong></div><p>订单 <b className="mono">{item.orderId}</b></p>{item.state === 'PROPOSED' && <><p className="hint">{expired ? '本次确认已过期，请重新查询订单。' : stale ? '会话已更新，请重新核实当前要操作的订单。' : '确认后将尝试取消这张未支付订单。请核对订单号。'}</p><button className="primary" disabled={busy || expired || stale || !item.confirmationToken} onClick={confirm}>{busy ? '正在确认…' : '确认取消此订单'}</button></>}{['UNKNOWN', 'NEEDS_REVIEW'].includes(item.state) && <p className="hint">正在核查原操作收据。结果确认前不会再次提交取消。</p>}{item.state === 'SUCCEEDED' && <p>已收到原订单系统的取消收据。</p>}{item.state === 'REJECTED' && <p>订单系统拒绝了本次取消，请重新查询当前订单状态。</p>}{(error || operation.error) && <p className="inline-error" role="alert">{error || operation.error}</p>}</div>;
}
export function EvidenceCards({ items, detailed = false }: { items: Evidence[]; detailed?: boolean }) {
  return <div className="evidence-list">{items.map(item => <details className="evidence" key={item.documentId} open={detailed || undefined}><summary><span className="document-symbol">▤</span><span><b>{item.title}</b><small>已审核 · 版本 {item.version}{item.sourceKind === 'SYNTHETIC_DEMO' ? ' · 演示政策' : ''}</small></span><span>展开原文</span></summary><div className="evidence-content"><p>{item.fullContent}</p><div className="evidence-meta">生效时间：{time(item.validFrom)}{item.validTo ? ` 至 ${time(item.validTo)}` : ''}<br/>来源：{/^https?:\/\//.test(item.sourceUri) ? <a href={item.sourceUri} target="_blank" rel="noreferrer">查看原始来源</a> : item.sourceUri}</div></div></details>)}</div>;
}
