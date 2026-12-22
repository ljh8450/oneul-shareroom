import { spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { chmodSync, mkdtempSync, rmdirSync, unlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../../', import.meta.url));
const project = 'shareroom-drill-' + randomBytes(12).toString('hex');
const prefix = 'DELIVERY_DRILL ';
const services = ['postgres', 'app', 'prometheus', 'alertmanager', 'relay'];

function check(ok, step) {
  if (!ok) throw new Error(step);
}

// Fail before starting a container if a shared Compose file changes our isolation boundary.
export function checkPlan(config) {
  check(Object.keys(config.services).sort().join() === [...services].sort().join(), 'unexpected-services');
  check(config.networks.metrics.internal === true && !config.networks.metrics.external, 'network');
  for (const service of Object.values(config.services)) {
    check(Object.keys(service.networks ?? {}).join() === 'metrics' && !service.network_mode
      && !service.ports?.length && !service.privileged, 'service-network');
    check(!Object.keys(service.environment ?? {}).some(name => name.includes('INCIDENT_GITHUB')), 'live-receiver');
  }
  const app = config.services.app.environment;
  check(app.SPRING_DATASOURCE_URL === 'jdbc:postgresql://postgres:5432/metrics'
    && app.SPRING_PROFILES_ACTIVE === 'metrics' && !app.SHAREROOM_AI_API_KEY, 'fixture');
  check(['SHAREROOM_AI_WORKER_ENABLED', 'SHAREROOM_NOTICES_SCHEDULER_ENABLED', 'SHAREROOM_PUSH_WORKER_ENABLED']
    .every(key => app[key] === 'false'), 'worker');
  check(config.services.relay.command.includes('-Dloader.main=com.oneul.shareroom.incident.DeliveryDrill'), 'entrypoint');
}

const marks = ['queuedMs', 'pendingMs', 'firingMs', 'detectedMs', 'assignedMs', 'acceptedMs', 'clearMs', 'resolvedMs'];
export function summary(output) {
  const lines = output.split(/\r?\n/).filter(line => line.startsWith(prefix));
  check(lines.length === 1, 'missing-summary');
  const sample = JSON.parse(lines[0].slice(prefix.length));
  const fields = { incidents: 1, assignments: 1, resolved: 1, sameIncident: true,
    mockPushAccepted: 1, operatorReceived: false };
  check(Object.entries(fields).every(([key, value]) => sample[key] === value), 'delivery-totals');
  let prior = 0;
  for (const key of marks) {
    const value = sample[key];
    check(Number.isSafeInteger(value) && value >= prior, 'timeline');
    fields[key] = prior = value;
  }
  // Both ends of each interval are sampled with a 2 s poll. Allow 5 s for observation jitter.
  check(fields.pendingMs >= 300_000 && fields.firingMs >= 420_000 && fields.firingMs - fields.pendingMs >= 115_000
    && fields.resolvedMs - fields.acceptedMs >= 30_000 && fields.resolvedMs - fields.clearMs >= 25_000, 'thresholds');
  return fields;
}

function execute(program, args, cwd, env, timeout, step) {
  const child = spawnSync(program, args, { cwd, env, timeout, encoding: 'utf8', maxBuffer: 8 * 1024 * 1024 });
  if (step === 'compile' && child.status !== 0) {
    const location = (child.stderr ?? '').match(/(DeliveryDrill|LocalOnCall|InteractionFixture)\.java:(\d{1,5}):/);
    if (location) throw new Error('compile-' + location[1].toLowerCase() + '-' + location[2]);
  }
  check(child.status === 0, step);
  return child.stdout.trim();
}

function run() {
  check(process.platform === 'linux' && process.argv.length === 2, 'linux-local-only');
  const env = { HOME: process.env.HOME, PATH: process.env.PATH, LANG: 'C.UTF-8', JAVA_HOME: process.env.JAVA_HOME };
  execute('./gradlew', ['--no-daemon', '--console=plain', '-I', '../ops/metrics/drill.gradle',
    'bootJar', 'compileDeliveryDrill'], join(root, 'backend'), env, 360_000, 'compile');
  const folder = mkdtempSync(join(tmpdir(), 'shareroom-drill-'));
  const files = [];
  let launched = false;
  const compose = (command, seconds, step) => execute('docker', ['--host', 'unix:///var/run/docker.sock',
    'compose', '--env-file', '/dev/null', '-p', project, '-f', 'compose.yaml', '-f', 'compose.alerts.yaml',
    '-f', 'compose.drill.yaml', ...command], join(root, 'ops/metrics'), env, seconds * 1000, step);
  try {
    // Docker bind-mounted secrets must be readable by the non-root Prometheus and Alertmanager users.
    // The host directory stays 0700. Grafana's required file variable is never mounted in this drill.
    for (const key of ['SHAREROOM_METRICS_TOKEN_FILE', 'SHAREROOM_INCIDENT_ALERT_TOKEN_FILE', 'SHAREROOM_GRAFANA_PASSWORD_FILE']) {
      const path = join(folder, key);
      writeFileSync(path, randomBytes(32).toString('hex'), { flag: 'wx' });
      files.push(path);
      chmodSync(path, 0o444);
      env[key] = path;
    }
    checkPlan(JSON.parse(compose(['config', '--format', 'json'], 20, 'compose-config')));
    launched = true;
    compose(['up', '-d', '--wait', ...services], 210, 'start');
    const id = compose(['ps', '-q', 'relay'], 15, 'find-relay');
    check(/^[0-9a-f]{64}$/.test(id), 'relay-container');
    const status = execute('docker', ['--host', 'unix:///var/run/docker.sock', 'wait', id],
      root, env, 780_000, 'deadline');
    const log = compose(['logs', '--no-color', '--no-log-prefix', 'relay'], 15, 'relay-result');
    if (status !== '0') {
      const reason = log.match(/^DRILL_FAILED ([a-z-]{1,50})$/m)?.[1];
      throw new Error(reason ?? 'relay-exit');
    }
    return summary(log);
  } finally {
    try {
      if (launched) compose(['down', '--volumes', '--timeout', '5'], 50, 'cleanup');
    } finally {
      for (const path of files) unlinkSync(path);
      rmdirSync(folder);
    }
  }
}

if (fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    console.log(prefix + JSON.stringify(run()));
  } catch (error) {
    // Do not publish raw Compose logs, SQL, exception messages, payloads or generated credentials.
    console.error('DELIVERY_DRILL_FAILED ' + (/^[a-z-]{1,50}(-\d{1,5})?$/.test(error.message) ? error.message : 'invalid-output'));
    process.exitCode = 1;
  }
}
