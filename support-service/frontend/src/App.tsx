import { useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { api, post, problem, roleLabel, session } from './api';
import type { Actor } from './api';
import { useResource } from './hooks';
import { Chat } from './Chat';
import { Cases } from './Cases';
import { Knowledge } from './Knowledge';
import { KnowledgeGaps } from './KnowledgeGaps';
import { Preferences } from './Preferences';
import { entryContext, entryDraft, entryPage, h5BackUrl, h5LoginUrl, integratedH5 } from './h5';
import './h5.css';

export function App() {
  const [actor, setActor] = useState<Actor>(); const [booting, setBooting] = useState(true); const [page, setPage] = useState(integratedH5 ? entryPage : 'chat');
  const [authAttempt, setAuthAttempt] = useState(0);
  const [chatOpened, setChatOpened] = useState(!integratedH5 || entryPage === 'chat');
  const [knowledgeScope, setKnowledgeScope] = useState<string>();
  const [preferences, setPreferences] = useState(false); const [error, setError] = useState('');
  const health = useResource<{ demo: boolean }>('/api/health');
  useEffect(() => {
    if (!integratedH5) return;
    document.title = '智能客服 · 黑马点评';
    document.querySelector('meta[name="theme-color"]')?.setAttribute('content', '#ff6633');
    const viewport = window.visualViewport;
    const resize = () => document.documentElement.style.setProperty('--h5-height', `${viewport?.height ?? window.innerHeight}px`);
    resize(); viewport?.addEventListener('resize', resize);
    return () => { viewport?.removeEventListener('resize', resize); document.documentElement.style.removeProperty('--h5-height'); };
  }, []);
  useEffect(() => {
    let active = true;
    setBooting(true);
    if (integratedH5 && !session.get()) { window.location.replace(h5LoginUrl()); return; }
    if (session.get()) api<Actor>('/api/session').then(value => { if (active) setActor(value); }).catch(failure => { if (active) setError(problem(failure)); }).finally(() => { if (active) setBooting(false); });
    else setBooting(false);
    function expired() { session.clear(); setActor(undefined); setError('登录已过期，请重新登录。'); if (integratedH5) window.location.replace(h5LoginUrl()); }
    window.addEventListener('session-expired', expired); return () => { active = false; window.removeEventListener('session-expired', expired); };
  }, [authAttempt]);
  async function logout() { try { await post('/auth/logout', {}); session.clear(); setActor(undefined); setKnowledgeScope(undefined); setPage('chat'); } catch (failure) { setError(problem(failure)); } }
  if (booting) return <div className="boot">正在连接服务中心…</div>;
  if (!actor && session.get()) return <div className="boot"><div><p role="alert">{error || '暂时无法验证登录状态，请重新连接。'}</p><button className="primary" onClick={() => { setError(''); setAuthAttempt(value => value + 1); }}>重新连接</button></div></div>;
  if (!actor && integratedH5) return <div className="boot"><a href={h5LoginUrl()}>前往点评登录</a></div>;
  if (!actor) return <Login onLogin={setActor} notice={error} demo={health.data?.demo ?? false} />;
  if (integratedH5) return <div className="app-shell h5-shell">
    <header className="h5-header"><a href={h5BackUrl()} className="h5-back" aria-label="返回点评">‹</a><div><b>点评智能客服</b><small>用券咨询 · 订单售后</small></div><button className="text-button" onClick={() => setPreferences(true)}>偏好</button></header>
    <nav className="h5-tabs" aria-label="客服导航"><button className={page === 'chat' ? 'active' : ''} onClick={() => { setChatOpened(true); setPage('chat'); }}>在线咨询</button><button className={page === 'cases' ? 'active' : ''} onClick={() => setPage('cases')}>我的工单</button></nav>
    {health.data?.demo && <div className="demo-banner">本地演示环境 · 不发生真实支付或退款</div>}
    {error && <div className="notice error" role="alert">{error}<button onClick={() => setError('')}>关闭</button></div>}
    <main>{chatOpened && <div hidden={page !== 'chat'} className="h5-chat-page"><Chat actor={actor} openCases={() => setPage('cases')} context={entryContext} initialDraft={entryDraft} mobile /></div>}{page === 'cases' && <Cases actor={actor} customerView />}</main>
    {preferences && <Preferences actor={actor} onClose={() => setPreferences(false)} />}
  </div>;
  const operator = actor.role === 'ADMIN' || actor.role === 'AGENT';
  const knowledge = ['ADMIN', 'KNOWLEDGE_EDITOR', 'KNOWLEDGE_REVIEWER'].includes(actor.role);
  return <div className="app-shell">
    <header className="topbar"><a className="brand" href="#" onClick={event => { event.preventDefault(); setPage('chat'); }}><span className="brand-mark">点</span><span>点评<span className="brand-sub">服务中心</span></span></a>
      <nav aria-label="主导航"><button className={page === 'chat' ? 'active' : ''} onClick={() => setPage('chat')}>智能客服</button><button className={page === 'cases' ? 'active' : ''} onClick={() => setPage('cases')}>{operator ? '坐席工作台' : '我的工单'}</button>{knowledge && <button className={page === 'knowledge' ? 'active' : ''} onClick={() => setPage('knowledge')}>知识管理</button>}{actor.role !== 'CUSTOMER' && <button className={page === 'improvements' ? 'active' : ''} onClick={() => setPage('improvements')}>知识改进</button>}</nav>
      <div className="account"><span className="avatar">{roleLabel[actor.role].slice(0, 1)}</span><div><b>{roleLabel[actor.role]}</b><small>账户 {actor.userId}</small></div><button className="text-button" onClick={() => setPreferences(true)}>偏好</button><button className="text-button" onClick={logout}>退出</button></div>
    </header>
    {health.data?.demo && <div className="demo-banner"><span className="dot"/>本地演示环境 · 演示订单不会触发真实支付或退款</div>}
    {error && <div className="notice error" role="alert">{error}<button onClick={() => setError('')}>关闭</button></div>}
    <main>{page === 'chat' && <Chat actor={actor} openCases={() => setPage('cases')} />}{page === 'cases' && <Cases actor={actor} />}{page === 'knowledge' && knowledge && <Knowledge actor={actor} initialShop={knowledgeScope} />}{page === 'improvements' && actor.role !== 'CUSTOMER' && <KnowledgeGaps actor={actor} openKnowledge={shop => { setKnowledgeScope(shop); setPage('knowledge'); }} />}</main>
    {preferences && <Preferences actor={actor} onClose={() => setPreferences(false)} />}
  </div>;
}
function Login({ onLogin, notice, demo }: { onLogin: (actor: Actor) => void; notice: string; demo: boolean }) {
  const [phone, setPhone] = useState(''); const [code, setCode] = useState(''); const [error, setError] = useState(notice); const [busy, setBusy] = useState(false); const [sent, setSent] = useState(false);
  async function sendCode() { setBusy(true); setError(''); try { await post('/auth/code', { phone }); setSent(true); } catch (failure) { setError(problem(failure)); } finally { setBusy(false); } }
  async function login(event: FormEvent) { event.preventDefault(); setBusy(true); setError(''); try { const result = await post<{ data: string }>('/auth/login', { phone, code }); session.set(result.data); onLogin(await api<Actor>('/api/session')); } catch (failure) { session.clear(); setError(problem(failure)); } finally { setBusy(false); } }
  return <div className="login-layout"><section className="login-story"><div className="brand light"><span className="brand-mark">点</span>点评 · 服务中心</div><p className="eyebrow">每一个问题，都有下一步</p><h1>好好生活，<br/>服务问题交给我们。</h1><p>从优惠券使用规则到订单售后，<br/>查证有依据，操作有确认，问题有人跟进。</p><div className="story-grid"><div><span>01</span><b>查得到依据</b><p>规则原文与适用版本随时可查</p></div><div><span>02</span><b>办得明白</b><p>重要操作由你核对并确认</p></div><div><span>03</span><b>接得住问题</b><p>复杂情况交接人工继续处理</p></div></div></section>
    <section className="login-form-panel"><form className="login-card" onSubmit={login}><span className="pill">欢迎回来</span><h2>登录服务中心</h2><p className="muted">使用你的点评账户继续</p><label htmlFor="phone">手机号码</label><input id="phone" type="tel" inputMode="numeric" autoComplete="tel" required pattern="1[3-9][0-9]{9}" maxLength={11} placeholder="请输入手机号码" value={phone} onChange={event => setPhone(event.target.value)} /><label htmlFor="code">验证码</label><div className="input-action"><input id="code" inputMode="numeric" autoComplete="one-time-code" required pattern="[0-9]{6}" maxLength={6} placeholder="6 位验证码" value={code} onChange={event => setCode(event.target.value)} /><button type="button" disabled={busy || !/^1[3-9]\d{9}$/.test(phone)} onClick={sendCode}>{sent ? '重新获取' : '获取验证码'}</button></div>{error && <p className="inline-error" role="alert">{error}</p>}{sent && <p className="hint" role="status">{demo ? '验证码已生成，请从本地演示启动终端查看。' : '验证码已请求，请按点评登录方式获取。'}</p>}<button className="primary full" disabled={busy} type="submit">{busy ? '正在连接…' : '登录并继续'}<span>→</span></button><p className="login-footnote">仅查看本人订单。人工客服和知识管理功能按账户权限开放。</p>{demo && <p className="demo-note">本地演示账户与登录说明见项目启动文档。</p>}</form></section>
  </div>;
}
