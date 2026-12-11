import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';

const [project, output] = process.argv.slice(2);
assert.match(project ?? '', /^shareroom-alerts-[a-z0-9-]+$/, 'A dedicated local Compose project is required');
const base = fileURLToPath(new URL('./compose.yaml', import.meta.url));
const alerts = fileURLToPath(new URL('./compose.alerts.yaml', import.meta.url));
const args = ['compose', '-p', project, '-f', base, '-f', alerts];
const docker = (...command) => execFileSync('docker', [...args, ...command],
  { encoding: 'utf8', timeout: 30_000 }).trim();
const sql = (statement) => execFileSync('docker', [...args, 'exec', '-T', 'postgres',
  'psql', '-U', 'metrics', '-d', 'metrics', '-v', 'ON_ERROR_STOP=1', '-qAt'],
{ input: statement, encoding: 'utf8', timeout: 10_000 }).trim();
const secret = (await readFile(process.env.SHAREROOM_GRAFANA_PASSWORD_FILE, 'utf8')).trim();
const grafana = 'http://127.0.0.1:13000';
const auth = { Authorization: 'Basic ' + Buffer.from('admin:' + secret).toString('base64') };
const health = async () => {
  try {
    const reply = await fetch('http://127.0.0.1:18080/actuator/health', { signal: AbortSignal.timeout(6_000) });
    return reply.status === 200 && (await reply.json()).status === 'UP';
  } catch {
    return false;
  }
};
const query = async expression => {
  const url = grafana + '/api/datasources/proxy/uid/shareroom-prometheus/api/v1/query?'
    + new URLSearchParams({ query: expression });
  const response = await fetch(url, { headers: auth, signal: AbortSignal.timeout(6_000) });
  if (!response.ok) return null;
  const result = (await response.json()).data.result;
  return result.length === 1 ? Number(result[0].value[1]) : null;
};
const incident = kind => JSON.parse(sql(`
  SELECT coalesce((SELECT row_to_json(i) FROM (
    SELECT id, kind, component, detected_at, recovered_at FROM incidents WHERE kind='${kind}'
    ORDER BY detected_at DESC LIMIT 1) i)::text, 'null');
`));
const history = id => sql(`
  SELECT action || ' ' || occurred_at FROM incident_actions WHERE incident_id='${id}' ORDER BY id;
`).split('\n').filter(Boolean);
const firing = 'ALERTS{alertname="ShareRoomPushBacklog",alertstate="firing"}';
async function until(read, matches, name, seconds) {
  const deadline = Date.now() + seconds * 1000;
  do {
    const result = await read();
    if (matches(result)) return result;
    await delay(2000);
  } while (Date.now() < deadline);
  throw new Error('Timed out: ' + name);
}
const at = () => new Date().toISOString();
const evidence = {};
await until(health, Boolean, 'app health', 90);
await until(() => query('shareroom:push_backlog_clear'), v => v === 1, 'quiet push queues', 90);
assert.equal(sql('SELECT count(*) FROM incidents;'), '0', 'Use a fresh drill database');
evidence.baselineAt = at();
const team = randomUUID();
const notice = randomUUID();
let stopped = false;
try {
  sql(`INSERT INTO teams(id,name) VALUES ('${team}', 'Synthetic alert drill');
       INSERT INTO notice_dispatches(id,team_id,kind,title,body,deliver_at,status)
       VALUES ('${notice}','${team}','TEAM','Synthetic','Synthetic',now()-interval '6 minutes','PENDING');`);
  evidence.backlogInjectedAt = at();
  const push = await until(() => incident('DELIVERY_DELAY'), Boolean, 'push incident', 215);
  assert.equal(push.component, 'PUSH');
  assert.equal(await health(), true);
  assert.equal(await query(firing), 1);
  evidence.push = { ...push, observedInDashboardAt: at(), healthWhileFiring: 'UP' };
  console.log('PASS backlog alert while HTTP health is UP');

  docker('stop', 'app');
  stopped = true;
  evidence.appStoppedAt = at();
  assert.equal(await health(), false);
  const outage = await until(() => incident('UNAVAILABLE'), Boolean, 'external health incident', 260);
  evidence.outage = { ...outage, observedAt: at() };
  assert.notEqual(push.id, outage.id);
  assert.equal(incident('DELIVERY_DELAY').recovered_at, null);
  console.log('PASS independent outage and no false push recovery during missing metrics');
  // Clear the synthetic queue independently, then restart the app when measuring recovery.
  sql(`DELETE FROM notice_dispatches WHERE id='${notice}';`);
  evidence.queueClearedAt = at();
  docker('start', 'app');
  stopped = false;
  evidence.appRestartedAt = at();
  await until(health, Boolean, 'restored health', 100);
  evidence.healthRestoredAt = at();
  await until(() => query('shareroom:push_backlog_clear'), v => v === 1, 'fresh clear sample', 120);
  const resolvedPush = await until(() => incident('DELIVERY_DELAY'), v => Boolean(v?.recovered_at), 'push recovery', 180);
  const resolvedOutage = await until(() => incident('UNAVAILABLE'), v => Boolean(v?.recovered_at), 'health recovery', 180);
  assert.equal(resolvedPush.id, push.id);
  assert.equal(resolvedOutage.id, outage.id);
  assert.equal(await query(firing), null);
  assert.equal(sql('SELECT count(*) FROM incidents;'), '2');
  for (const item of [resolvedPush, resolvedOutage]) {
    const actions = history(item.id);
    assert.deepEqual(actions.map(line => line.split(' ')[0]),
      ['MONITOR_DETECTED', 'MONITOR_RECOVERED', 'RECOVERY_CONFIRMED']);
    evidence[item.kind === 'DELIVERY_DELAY' ? 'push' : 'outage'].recoveredAt = item.recovered_at;
    evidence[item.kind === 'DELIVERY_DELAY' ? 'push' : 'outage'].actions = actions;
  }
  console.log('PASS two original incidents recovered with both histories and no firing alert');
  if (output) await writeFile(output, JSON.stringify(evidence, null, 2) + '\n');
  else console.log(JSON.stringify(evidence, null, 2));
} finally {
  if (stopped) docker('start', 'app');
  sql(`DELETE FROM notice_dispatches WHERE id='${notice}'; DELETE FROM teams WHERE id='${team}';`);
}
