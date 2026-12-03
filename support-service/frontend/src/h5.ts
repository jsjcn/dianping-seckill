export const integratedH5 = window.location.pathname === '/support' || window.location.pathname.startsWith('/support/');

const query = new URLSearchParams(window.location.search);
function businessId(name: string) {
  const value = query.get(name) ?? '';
  return /^[1-9][0-9]{0,18}$/.test(value) ? value : '';
}
export const entryContext = {
  shopId: businessId('shopId'), voucherId: businessId('voucherId'), orderId: businessId('orderId'),
};
export type EntryContext = typeof entryContext;
export const entryPage = query.get('page') === 'cases' ? 'cases' : 'chat';
export const entryDraft = query.get('intent') === 'orders' ? '查看我的订单' : '';
export function h5LoginUrl() {
  return '/login.html?returnTo=' + encodeURIComponent(window.location.pathname + window.location.search);
}
export function h5BackUrl() {
  return entryContext.shopId ? '/shop-detail.html?id=' + entryContext.shopId : '/info.html';
}
