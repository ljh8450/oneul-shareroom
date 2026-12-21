import assert from 'node:assert/strict';
import { createHmac, randomUUID } from 'node:crypto';
import { resolve } from 'node:path';

export async function exerciseBilling({ page, signIn, address, output }) {
  const lead = await page({ width: 390, height: 844 });
  await lead.goto(address + '/teams');
  await signIn(lead, 'repeat-a');
  await lead.getByRole('heading', { name: '내 팀', exact: true }).waitFor();
  const csrf = (await (await lead.request.get(address + '/api/csrf')).json()).token;
  const teamResponse = await lead.request.post(address + '/api/teams', {
    headers: { 'X-CSRF-TOKEN': csrf, 'Idempotency-Key': randomUUID() }, data: { name: '구독 검증 팀' },
  });
  assert.equal(teamResponse.status(), 201);
  const team = (await teamResponse.json()).id;
  const teamUrl = address + '/teams/' + team;
  const panel = lead.getByRole('region', { name: '팀 구독', exact: true });
  async function openBilling() {
    await lead.goto(teamUrl);
    const views = lead.getByRole('group', { name: '팀 보기', exact: true });
    await views.getByRole('button', { name: /^설정( 바로가기)?$/ }).click();
    await views.getByRole('button', { name: /^결제( 바로가기)?$/ }).click();
  }
  // Keep both hosted pages on this computer. The application still creates each session through the provider API.
  await lead.route('https://checkout.stripe.com/**', route => route.fulfill({ body: 'Fixture checkout' }));
  await lead.route('https://billing.stripe.com/**', route => route.fulfill({ body: 'Fixture portal' }));
  await openBilling();
  await panel.getByText('구독 없음', { exact: true }).waitFor();
  await panel.getByRole('button', { name: '테스트 결제 시작' }).click();
  await lead.waitForURL('https://checkout.stripe.com/**');
  const order = new URL(lead.url()).pathname.split('/').at(-1);
  const created = Math.floor(Date.now() / 1000);
  const month = 2592000, metadata = { team, order, plan: 'TEAM_MONTHLY' };
  const price = { id: 'price_fixture', unit_amount: 14900, currency: 'krw', recurring: { interval: 'month', interval_count: 1 } };
  async function send(type, end, id = 'evt_' + randomUUID()) {
    const subscription = 'sub_' + order, customer = 'cus_' + order;
    const paid = type === 'invoice.paid';
    const invoice = type.startsWith('invoice.');
    const object = invoice ? {
      id: 'in_' + end, subscription, customer, subscription_details: { metadata },
      status: paid ? 'paid' : 'open', amount_paid: paid ? 14900 : 0, amount_due: 14900,
      amount_remaining: paid ? 0 : 14900, currency: 'krw', lines: { data: [{
        subscription, type: 'subscription', quantity: 1, amount: 14900, price, period: { start: end - month, end },
      }] },
    } : { id: subscription, customer, metadata, status: 'canceled', items: { data: [{ quantity: 1, price }] } };
    const body = JSON.stringify({ type, id, created, api_version: '2024-06-20', livemode: false, data: { object } });
    const now = Math.floor(Date.now() / 1000);
    const signature = createHmac('sha256', 'whsec_fixture').update(now + '.' + body).digest('hex');
    const result = await fetch(address + '/api/billing/events', { method: 'POST', body,
      headers: { 'Content-Type': 'application/json', 'Stripe-Signature': 't=' + now + ',v1=' + signature } });
    assert.equal(result.status, 204, await result.text());
  }
  await openBilling();
  await panel.getByText('결제 대기', { exact: true }).waitFor();
  await send('invoice.paid', created + month);
  await panel.getByRole('button', { name: '구독 상태 새로고침' }).click();
  await panel.getByText('구독 중', { exact: true }).waitFor();
  await panel.getByRole('button', { name: '결제 관리·취소' }).click();
  await lead.waitForURL('https://billing.stripe.com/**');
  await send('invoice.payment_failed', created + 2 * month);
  await openBilling();
  await panel.getByText('결제 실패', { exact: true }).waitFor();
  await panel.getByText(/결제 관리·취소에서 결제 수단을 확인/).waitFor();
  assert.equal(await panel.getByRole('button', { name: '테스트 결제 시작' }).count(), 0);
  await panel.screenshot({ path: resolve(output, '157-payment-failed.png') });
  const renewal = 'evt_' + randomUUID();
  await send('invoice.paid', created + 2 * month, renewal);
  await send('invoice.paid', created + 2 * month, renewal);
  await send('invoice.payment_failed', created + 2 * month);
  await panel.getByRole('button', { name: '구독 상태 새로고침' }).click();
  await panel.getByText('구독 중', { exact: true }).waitFor();
  await panel.screenshot({ path: resolve(output, '157-payment-recovered.png') });
  await send('customer.subscription.deleted', created + 2 * month);
  await panel.getByRole('button', { name: '구독 상태 새로고침' }).click();
  await panel.getByText('구독 취소', { exact: true }).waitFor();
  await panel.getByText(/자동 갱신이 중단됐어요.*결제한 기간/).waitFor();
  await panel.getByText(/기존 이용 기간과 겹치지 않게/).waitFor();
  assert.equal(Date.parse(await panel.locator('time').getAttribute('datetime')) / 1000, created + 2 * month);
  await panel.getByText('최근 결제 이력').click();
  assert.equal(await panel.getByRole('listitem').count(), 5);
  const effective = await (await lead.request.get(address + '/api/teams/' + team + '/entitlement')).json();
  assert.equal(effective.plan, 'PAID');
  assert.equal(Date.parse(effective.validUntil) / 1000, created + 2 * month);
  assert.equal(await lead.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
  await panel.scrollIntoViewIfNeeded();
  await panel.screenshot({ path: resolve(output, '58-billing-mobile.png') });
  await lead.close();
  console.log('PASS AT-34 leader checkout, active, portal, failed renewal, paid retry, duplicate and canceled paid-through history');
}
