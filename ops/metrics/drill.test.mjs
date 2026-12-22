import assert from 'node:assert/strict';
import test from 'node:test';
import { checkPlan, summary } from './drill.mjs';

function plan() {
  const services = Object.fromEntries(['postgres', 'app', 'prometheus', 'alertmanager', 'relay']
    .map(name => [name, { networks: { metrics: null } }]));
  services.relay.command = ['java', '-Dloader.main=com.oneul.shareroom.incident.DeliveryDrill'];
  services.app.environment = {
    SPRING_DATASOURCE_URL: 'jdbc:postgresql://postgres:5432/metrics', SPRING_PROFILES_ACTIVE: 'metrics',
    SHAREROOM_AI_WORKER_ENABLED: 'false', SHAREROOM_NOTICES_SCHEDULER_ENABLED: 'false', SHAREROOM_PUSH_WORKER_ENABLED: 'false',
  };
  return { networks: { metrics: { internal: true } }, services };
}

test('refuse a public port, outside network, active worker, external endpoint or production relay', () => {
  checkPlan(plan());
  for (const change of [
    p => p.services.app.ports = ['8080:8080'],
    p => p.networks.metrics.internal = false,
    p => p.services.relay.networks.ui = null,
    p => p.services.app.environment.SHAREROOM_PUSH_WORKER_ENABLED = 'true',
    p => p.services.app.environment.SPRING_DATASOURCE_URL = 'jdbc:postgresql://example.invalid:5432/metrics',
    p => p.services.relay.environment = { SHAREROOM_INCIDENT_GITHUB_REPOSITORY: 'external/fixture' },
    p => p.services.relay.command = ['java', '-Dloader.main=com.oneul.shareroom.incident.IncidentRelay'],
  ]) {
    const config = plan();
    change(config);
    assert.throws(() => checkPlan(config));
  }
});

const valid = { incidents: 1, assignments: 1, resolved: 1, sameIncident: true, mockPushAccepted: 1,
  operatorReceived: false, queuedMs: 15_000, pendingMs: 330_000, firingMs: 450_000, detectedMs: 456_000,
  assignedMs: 457_000, acceptedMs: 458_000, clearMs: 492_000, resolvedMs: 530_000 };
const log = values => 'DELIVERY_DRILL ' + JSON.stringify({ ...valid, ...values }) + '\n';

test('output is a single aggregate without fixture identifiers or raw payloads', () => {
  assert.deepEqual(summary('unrelated log\n' + log({ id: 'fixture', body: 'fixture' })), valid);
  assert.throws(() => summary('no results'));
  assert.throws(() => summary(log() + log()));
});

test('reject duplicates, partial recovery, premature alerts, invalid order and claims about a human', () => {
  for (const change of [
    { incidents: 2 }, { assignments: 0 }, { sameIncident: false }, { resolved: 0 }, { mockPushAccepted: 2 },
    { operatorReceived: true }, { pendingMs: 299_999 }, { pendingMs: 400_000 }, { firingMs: 419_999 },
    { detectedMs: 20 }, { acceptedMs: null }, { resolvedMs: 499_000 },
  ]) assert.throws(() => summary(log(change)));
});
