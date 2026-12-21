// Offline release check. Run from the repository root in a checkout with the
// separately released worker commit. Never read credentials or contact the provider.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, writeFileSync, unlinkSync, rmdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { DatabaseSync } from 'node:sqlite';

const source = '69f884f3ef2fb5cc3a43b12df3feff1c5221ff5d';
const expected = 'https://oneul-shareroom.onrender.com/actuator/health';
const show = (ref, file) => execFileSync('git', ['show', ref + ':ops/pilot-health/' + file], {encoding:'utf8'});
const endpoint = code => code.match(/const healthUrl = "([^"]+)"/)?.[1];
const app = execFileSync('git',['rev-parse','HEAD'],{encoding:'utf8'}).trim();
const target = endpoint(show(source,'worker.mjs'));
const cron = JSON.parse(show(source,'wrangler.jsonc')).triggers.crons;
assert.equal(target, expected);
assert.deepEqual(cron,['*/10 * * * *']);
assert.notEqual(endpoint(show(app,'worker.mjs')),expected,'Reconcile the new in-tree monitor with the external release');
console.log({app,source,target,cron,appTree:'pilot-only',liveState:'not queried'});

const dir = mkdtempSync(join(tmpdir(), 'oneul-monitor-'));
const created = [];
const database = new DatabaseSync(':memory:');
try {
  const tests=['incident-observation.test.mjs','incident-delivery.test.mjs'];
  for (const file of ['incident-observation.mjs','incident-delivery.mjs','incident-monitor.mjs',...tests]) {
    let module = show(source,file);
    if (file === 'incident-monitor.mjs') {
      assert.ok(module.includes('import { Client } from "pg";'));
      module = module.replace('import { Client } from "pg";','class Client { constructor() { throw Error("offline"); } }');
    }
    const path = join(dir,file);
    writeFileSync(path,module,{flag:'wx'});
    created.push(path);
  }
  execFileSync(process.execPath,['--test',...tests],{cwd:dir,stdio:'inherit'});
  const {IncidentMonitor} = await import(pathToFileURL(join(dir,'incident-monitor.mjs')));
  const storage = {
    transactionSync(fn) {
      database.exec('BEGIN');
      try { fn(); database.exec('COMMIT'); }
      catch (error) { database.exec('ROLLBACK'); throw error; }
    },
    sql: {exec(sql,...args) {
      if(sql.trimStart().startsWith('CREATE')) return database.exec(sql);
      const stmt = database.prepare(sql);
      if (stmt.columns().length) return {toArray:()=>stmt.all(...args)};
      return stmt.run(...args);
    }}
  };
  const monitor = new IncidentMonitor(storage,{});
  const episodes = () => database.prepare('SELECT * FROM health_episode').all();
  // A missed slot is not a successful or failed observation.
  monitor.record(false,1);
  monitor.record(false,3);
  assert.equal(episodes().length,0);
  monitor.record(false,4);
  const [opened] = episodes();
  assert.equal(opened.recovered,null);
  monitor.record(true,5);
  monitor.record(true,7);
  assert.equal(episodes()[0].recovered,null);
  monitor.record(true,8);
  assert.equal(episodes().length,1);
  assert.equal(episodes()[0].id,opened.id);
  assert.ok(episodes()[0].recovered);
  console.log('E27 PASS | missed slots reset streaks | 1 alert and 1 recovery | no real deliveries');
} finally {
  database.close();
  for(const file of created) unlinkSync(file);
  rmdirSync(dir);
}
