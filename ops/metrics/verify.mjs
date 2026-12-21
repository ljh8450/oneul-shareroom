import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';

const project = process.argv[2] ?? 'shareroom-metrics';
const output = process.argv[3];
const app = 'http://127.0.0.1:18080';
const grafana = 'http://127.0.0.1:13000';
const config = fileURLToPath(new URL('./compose.yaml', import.meta.url));
const token = (await readFile(process.env.SHAREROOM_METRICS_TOKEN_FILE, 'utf8')).trim();
const password = (await readFile(process.env.SHAREROOM_GRAFANA_PASSWORD_FILE, 'utf8')).trim();
const grafanaHeaders = { Authorization: 'Basic ' + Buffer.from('admin:' + password).toString('base64') };
const scrapeHeaders = { Authorization: 'Bearer ' + token };
const dashboardUid = 'shareroom-operations';
const db = (...args) => execFileSync('docker', args, { encoding: 'utf8', timeout: 15000 }).trim();
const compose = (...args) => db('compose', '-p', project, '-f', config, ...args);
const sql = input => execFileSync('docker', ['compose', '-p', project, '-f', config, 'exec', '-T', 'postgres',
  'psql', '-v', 'ON_ERROR_STOP=1', '-qAt', '-U', 'metrics', '-d', 'metrics'], { input, encoding: 'utf8', timeout: 15000 }).trim();
const status = async (url, headers) => (await fetch(url, { headers, signal: AbortSignal.timeout(5000) })).status;

async function query(expression) {
  const response = await fetch(grafana + '/api/datasources/proxy/uid/shareroom-prometheus/api/v1/query?'
    + new URLSearchParams({ query: expression }), { headers: grafanaHeaders, signal: AbortSignal.timeout(6000) });
  assert.equal(response.status, 200, expression);
  const body = await response.json();
  assert.equal(body.status, 'success', expression);
  return body.data.result.map(item => ({ labels: item.metric, value: Number(item.value[1]) }));
}

async function until(read, condition, description, timeout = 65000) {
  const limit = Date.now() + timeout;
  do {
    const result = await read();
    if (condition(result)) return result;
    await delay(1000);
  } while (Date.now() < limit);
  throw new Error('검증 대기 종료: ' + description);
}

const errors = 'sum(http_server_requests_seconds_count{status=~"5..",route!="scrape"}) or vector(0)';
const errorWindow = 'sum(increase(http_server_requests_seconds_count{status=~"5..",route!="scrape"}[5m])) or vector(0)';
const p95 = 'histogram_quantile(0.95,sum by(le)(rate(http_server_requests_seconds_bucket{route!="scrape"}[5m])))';
const pending = 'max(hikaricp_connections_pending)';
const backlog = 'shareroom_push_backlog{queue="notice_dispatch"}';
const oldest = 'shareroom_push_oldest_delay_seconds{queue="notice_dispatch"}';
const ai = 'sum(shareroom_ai_jobs_completed_total{outcome=~"failed|unconfigured"})';
const scalar = async expression => (await query(expression))[0]?.value;
const dashboard = await fetch(grafana + '/api/dashboards/uid/' + dashboardUid, { headers: grafanaHeaders });
assert.equal(dashboard.status, 200);
assert.equal((await dashboard.json()).dashboard.panels.length, 7);
assert.equal(await status(grafana + '/api/dashboards/uid/' + dashboardUid), 401);
assert.equal(await status(app + '/actuator/health'), 200);
assert.equal(await status(app + '/actuator/prometheus'), 401);
assert.equal(await status(app + '/actuator/prometheus', { Authorization: 'Bearer wrong' }), 401);
assert.equal(await status(app + '/actuator/metrics', scrapeHeaders), 404);
assert.equal(await status(app + '/actuator/prometheus', scrapeHeaders), 200);
await until(() => scalar('up{job="shareroom"}'), value => value === 1, 'Prometheus target');

const fixture = randomUUID();
const owner = randomUUID();
const team = randomUUID();
const job = randomUUID();
const notice = randomUUID();
const privateValue = 'synthetic-private-' + fixture;
// Start the 5xx counter before the baseline scrape so increase() has a prior sample.
assert.equal(await status(app + '/error'), 500);
await until(() => scalar(errors), value => value >= 1, 'initial HTTP series');
const before = { http5xx: await scalar(errors), pending: await scalar(pending),
  due: await scalar(backlog), oldest: await scalar(oldest), ai: await scalar(ai),
  p95seconds: await until(async () => {
    await status(app + '/actuator/health');
    return scalar(p95);
  }, value => Number.isFinite(value) && value > 0, 'baseline p95') };
assert.equal(before.due, 0);
assert.equal(before.oldest, 0);
assert.equal(await scalar('count(shareroom_push_backlog >= 0)'), 5);
assert.equal(await scalar('shareroom_push_backlog{queue="interaction"}'), 0);
assert.equal(await scalar('shareroom_push_interaction_unconfirmed'), 0);
assert.equal(await scalar('shareroom_push_interaction_expired_pending'), 0);
assert.equal(await scalar('shareroom_push_interaction_no_device'), 0);
assert.equal(await scalar('shareroom_ai_backlog'), 0);
assert.equal(await scalar('shareroom_ai_oldest_delay_seconds'), 0);

const target = compose('ps', '-q', 'postgres');
assert.ok(target);
try {
  sql(`INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name)
      VALUES('${owner}','https://synthetic.example','${fixture}','${privateValue}');
      INSERT INTO teams(id,name) VALUES('${team}','${privateValue}');
      INSERT INTO notice_dispatches(id,team_id,kind,title,body,deliver_at,status)
      VALUES('${notice}','${team}','TEAM','${privateValue}','${privateValue}',now()-interval '2 minutes','PENDING');
      INSERT INTO ai_jobs(id,owner_id,kind,input,status)
      VALUES('${job}','${owner}','PERSONAL_TEXT',jsonb_build_object('memo','${privateValue}'),'PENDING');`);
  const codes = await Promise.all(Array.from({ length: 8 }, () => status(app + '/error')));
  assert.ok(codes.every(code => code === 500));
  assert.equal(await status(app + '/api/teams/' + team + '?sample=' + privateValue), 401);
  await until(() => scalar(backlog), value => value === 1, 'queue depth');
  await until(() => scalar(ai), value => value > before.ai, 'AI failure outcome');
  assert.equal(sql(`SELECT error_code FROM ai_jobs WHERE id='${job}';`), 'PROVIDER_UNCONFIGURED');

  db('pause', target);
  const requests = Array.from({ length: 8 }, () => fetch(app + '/actuator/health',
    { signal: AbortSignal.timeout(40000) }).then(result => result.status).catch(() => 0));
  let underLoad;
  try {
    underLoad = await until(() => scalar(pending), value => value >= 1, 'database pool wait', 33000);
    await delay(12000);
  } finally {
    db('unpause', target);
    await Promise.all(requests);
  }
  await until(() => status(app + '/actuator/health'), code => code === 200, 'database recovery');
  await until(() => scalar(p95), value => Number.isFinite(value) && value > before.p95seconds,
    'post-load p95');
  const after = { http5xx: await scalar(errors), errors5m: await scalar(errorWindow),
    p95seconds: await scalar(p95), maxPending: underLoad, due: await scalar(backlog),
    oldest: await scalar(oldest), ai: await scalar(ai) };
  assert.ok(after.http5xx >= before.http5xx + 8);
  assert.ok(after.errors5m > 0 && Number.isFinite(after.p95seconds) && after.p95seconds > 0);
  assert.ok(after.oldest >= 120);
  const raw = await (await fetch(app + '/actuator/prometheus', { headers: scrapeHeaders })).text();
  for (const value of [owner, team, job, notice, privateValue, token]) assert.ok(!raw.includes(value));
  const allowedLabels = new Set(['route', 'method', 'status', 'le', 'queue', 'outcome', 'pool', 'feature', 'result']);
  const labels = [...raw.matchAll(/([A-Za-z_][A-Za-z0-9_]*)="/g)].map(match => match[1]);
  assert.ok(labels.every(label => allowedLabels.has(label)));
  const result = { status: 'passed', before, after, exposedLabels: [...new Set(labels)].sort(), panels: 7 };
  if (output) await writeFile(output, JSON.stringify(result, null, 2) + '\n');
  console.log(JSON.stringify(result));
} finally {
  sql(`DELETE FROM ai_jobs WHERE id='${job}';
      DELETE FROM notice_dispatches WHERE id='${notice}';
      DELETE FROM teams WHERE id='${team}';
      DELETE FROM accounts WHERE id='${owner}';`);
}
