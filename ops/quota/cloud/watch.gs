// Private, single-owner standalone Apps Script. No web app, spreadsheet or inbox.
function previewQuota() {
  return quotaLock_(function () {
    const store = PropertiesService.getUserProperties();
    if (store.getProperty('enabled')) throw new Error('STOP_BEFORE_RECONFIGURING');
    store.deleteProperty('preview');
    const cfg = quotaConfig_(store);
    const now = Date.now();
    const check = quotaRead_(cfg, store, now);
    const lines = check.rows.map(quotaLine_);
    console.log(lines.join('\n'));
    if (check.rows.some(r => !r.valid)) throw new Error('PREVIEW_INCOMPLETE');
    // A reviewed snapshot can be activated without polling the providers twice.
    quotaSave_(store, check.changes);
    store.setProperty('preview', JSON.stringify({now, lines, notify:check.rows.some(r => r.notify)}));
    return lines;
  });
}

// Run only after comparing previewQuota with Billing / Usage.
function startQuota() {
  return quotaLock_(function () {
    const store = PropertiesService.getUserProperties();
    if (store.getProperty('enabled') && quotaTimers_().length === 1) return;
    const cfg = quotaConfig_(store);
    const preview = JSON.parse(store.getProperty('preview') || 'null');
    const age = preview && Date.now() - preview.now;
    if (!preview || !(age >= 0 && age < 1800000)) throw new Error('PREVIEW_REQUIRED');
    const first = !store.getProperty('testSent');
    if (first || preview.notify) {
      quotaMail_(cfg, first ? '시험 및 첫 측정' : '재개 시 상태 변경', preview.lines);
      store.setProperty('testSent', '1');
      preview.notify = false;
      store.setProperty('preview', JSON.stringify(preview));
    }
    quotaPulse_(cfg);
    const timers = quotaTimers_();
    if (timers.length > 1) throw new Error('DUPLICATE_TIMER');
    if (!timers.length) ScriptApp.newTrigger('pollQuota').timeBased().everyMinutes(15).create();
    store.setProperty('enabled', '1');
    store.deleteProperty('preview');
    console.log('15분 예약 시작');
  });
}

function stopQuota() {
  return quotaLock_(function () {
    const store = PropertiesService.getUserProperties();
    store.deleteProperty('enabled');
    store.deleteProperty('preview');
    quotaTimers_().forEach(t => ScriptApp.deleteTrigger(t));
  });
}

function pollQuota() {
  return quotaLock_(function () {
    const store = PropertiesService.getUserProperties();
    if (!store.getProperty('enabled')) return;
    const cfg = quotaConfig_(store);
    const now = Date.now();
    const check = quotaRead_(cfg, store, now);
    const pending = JSON.parse(store.getProperty('outbox') || '[]');
    for (const row of check.rows) {
      if (row.notify) pending.push(quotaLine_(row));
    }
    // Keep at least the latest event for each provider if delivery repeatedly fails.
    const queue = pending.slice(-6);
    for (const name of ['Render', 'Supabase']) {
      if (!queue.some(line => line.startsWith(name))) {
        const last = pending.filter(line => line.startsWith(name)).pop();
        if (last) queue.unshift(last);
      }
    }
    // Save observations with their bounded pending notices before attempting delivery.
    if (queue.length) check.changes.outbox = JSON.stringify(queue);
    check.changes.last = JSON.stringify({now, lines: check.rows.map(quotaLine_)});
    quotaSave_(store, check.changes);
    if (queue.length) {
      quotaMail_(cfg, '사용량 및 조회 상태 변경', queue);
      store.deleteProperty('outbox');
    }
    // Independent liveness signal. Missing provider data is handled by evaluateQuota.
    quotaPulse_(cfg);
    store.setProperty('lastRun', String(now));
  });
}

// Safe for the editor's execution log. Never print request bodies or settings.
function quotaStatus() {
  const store = PropertiesService.getUserProperties();
  const last = JSON.parse(store.getProperty('last') || 'null');
  console.log('예약 수 ' + quotaTimers_().length + ' / 마지막 실행 ' +
    quotaTime_(Number(store.getProperty('lastRun')) || null) + '\n' +
    (last ? last.lines.join('\n') : '예약 실행 전'));
}

function quotaTimers_() {
  return ScriptApp.getProjectTriggers().filter(t => t.getHandlerFunction() === 'pollQuota');
}

function quotaLock_(run) {
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(1000)) throw new Error('QUOTA_BUSY');
  try { return run(); } finally { lock.releaseLock(); }
}

function quotaSave_(store, changes) {
  // State keys only contain printable ASCII, except the bounded Korean summaries.
  for (const k of Object.keys(changes)) {
    if (encodeURIComponent(changes[k]).replace(/%[0-9A-F]{2}/g, 'x').length > 8800) {
      throw new Error('STATE_SIZE');
    }
  }
  store.setProperties(changes);
}

function quotaConfig_(store) {
  const settings = PropertiesService.getScriptProperties();
  const cfg = settings.getProperties();
  const safe = x => typeof x === 'string' && x.length <= 254 && !/[\r\n]/.test(x);
  if (!safe(cfg.ALERT_TO) || !/^[a-zA-Z0-9._+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(cfg.ALERT_TO)) {
    throw new Error('ONE_RECIPIENT_REQUIRED');
  }
  // One-time transfer of manually entered secrets into per-user storage.
  // Never share the project, including with other editors who could change code.
  for (const key of ['RENDER_KEY','SUPABASE_TOKEN','HEALTHCHECK_ID']) {
    if (cfg[key]) {
      if (store.getProperty('enabled')) throw new Error('STOP_BEFORE_RECONFIGURING');
      if (store.getProperty('preview')) throw new Error('PREVIEW_REQUIRED');
      store.setProperty(key, cfg[key].trim());
      settings.deleteProperty(key);
    }
    cfg[key] = store.getProperty(key);
  }
  if (cfg.HEALTHCHECK_MODE === 'disabled') {
    if (cfg.HEALTHCHECK_ID && (store.getProperty('enabled') || store.getProperty('preview'))) {
      throw new Error('STOP_BEFORE_RECONFIGURING');
    }
    store.deleteProperty('HEALTHCHECK_ID');
    cfg.HEALTHCHECK_ID = null;
  } else if (cfg.HEALTHCHECK_ID) {
    const id = cfg.HEALTHCHECK_ID.replace(/^https:\/\/hc-ping\.com\//, '');
    if (!/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/i.test(id)) {
      throw new Error('CHECK_ID_INVALID');
    }
    cfg.HEALTHCHECK_ID = id;
  } else throw new Error('CHECK_ID_REQUIRED');
  if (store.getProperty('enabled') || store.getProperty('preview')) {
    if (store.getProperty('scope') !== quotaScope_(cfg)) throw new Error('CONFIG_CHANGED');
  } else {
    const scope = quotaScope_(cfg);
    if (scope !== store.getProperty('scope')) {
      if (JSON.parse(store.getProperty('outbox') || '[]').length) throw new Error('PENDING_MAIL');
      for (const k of ['q_render','q_supabase','cursor','testSent','lastRun','last']) store.deleteProperty(k);
      store.setProperty('scope', scope);
    }
  }
  return cfg;
}

function quotaScope_(cfg) {
  return JSON.stringify([cfg.ALERT_TO, cfg.RENDER_IDS, cfg.RENDER_BASE_AT, cfg.RENDER_BASE_BYTES,
    cfg.SUPABASE_ORG, !!cfg.HEALTHCHECK_ID]);
}

function quotaFetch_(url, token) {
  let response;
  try {
    response = UrlFetchApp.fetch(url, {
      method: 'get', followRedirects: false, muteHttpExceptions: true, escaping: false,
      headers: token ? { Authorization: 'Bearer ' + token, Accept: 'application/json' } : {}
    });
  } catch (_) { throw new Error('NETWORK'); }
  const code = response.getResponseCode();
  if (code !== 200) throw new Error('HTTP_' + code);
  return response;
}

function quotaGet_(url, token) {
  if (!/^https:\/\/api\.(render\.com\/v1\/metrics\/bandwidth\?|supabase\.com\/v2\/organizations\/)/.test(url) ||
      typeof token !== 'string' || !/^[!-~]{1,2048}$/.test(token)) throw new Error('REQUEST');
  const response = quotaFetch_(url, token);
  try { return JSON.parse(response.getContentText()); } catch (_) { throw new Error('INVALID_JSON'); }
}

function quotaPulse_(cfg) {
  if (!cfg.HEALTHCHECK_ID) return;
  try { quotaFetch_('https://hc-ping.com/' + cfg.HEALTHCHECK_ID, null); }
  catch (_) { throw new Error('HEARTBEAT_FAILED'); }
}

function quotaRead_(cfg, store, now) {
  const changes = {};
  const rows = ['render','supabase'].map(function (provider) {
    const key = 'q_' + provider;
    const prev = JSON.parse(store.getProperty(key) || 'null');
    let sample = null, problem = null;
    try {
      sample = provider === 'render'
        ? readRender(cfg, now, quotaGet_, JSON.parse(store.getProperty('cursor') || 'null'))
        : readSupabase(cfg, now, quotaGet_);
    } catch (error) {
      const code = String(error && error.message);
      if (code === provider.toUpperCase() + '_PENDING') {
        return {provider, valid: false, pending: true, notify: null, now};
      }
      problem = /^(?:HTTP_[1-5]\d{2}|(?:RENDER|SUPABASE)_(?:CONFIG|BASE_REQUIRED|CURSOR|ACCESS|GAP|DATA|PLAN|CYCLE|USAGE))$/.test(code)
        ? code : 'NO_DATA';
    }
    const result = evaluateQuota(prev, sample, now);
    if (provider === 'render') {
      if (result.valid) {
        const partial = sample.gaps > 0;
        result.state.coverage = {partial,reporting:sample.reporting,count:sample.count,gaps:sample.gaps};
        const previous = prev && prev.coverage;
        if (!result.notify && partial !== !!(previous && previous.partial)) {
          result.notify = partial ? 'partial' : 'filled';
        }
      }
      result.coverage = result.state.coverage;
    }
    changes[key] = JSON.stringify(result.state);
    if (result.valid && provider === 'render') changes.cursor = JSON.stringify(sample.cursor);
    return Object.assign({provider, now, problem}, result);
  });
  return {changes, rows};
}

function quotaTime_(ms) {
  return ms == null ? '없음' : new Date(ms + 32400000).toISOString().slice(0,16).replace('T',' ') + ' KST';
}

function quotaLine_(row) {
  const name = row.provider === 'render' ? 'Render (지정 서비스 추정)' : 'Supabase (조직 일반 송신)';
  if (row.pending) return name + ' · 첫 시간 집계 대기';
  const level = {normal:'정상',watch:'주의',warning:'경고',urgent:'긴급',danger:'위험',exhausted:'소진'};
  const event = {'partial':'일부 지표 미확인','filled':'집계 누락 해소',
    'check-data':'조회 실패','data-restored':'조회 재개','new-cycle':'주기 갱신',
    recovery:'위험 완화',escalation:'위험 상승'};
  const reason = {'rate-over-145MB':'하루 환산 145 MB 초과','forecast-limit':'주기 내 소진 예상',
    'within-48h':'48시간 내 소진 예상','observation-gap':'장기 수집 공백','near-term-limit':'단기 급증'};
  const gb = b => (b / 1e9).toFixed(3) + ' GB';
  const lines = [name + ' · ' + (event[row.notify] || '점검') + ' · ' + quotaTime_(row.now)];
  if (!row.valid) lines.push('최신 수치 미확인 (' + (row.problem || row.fault) + '), 키와 공급자 상태를 확인하세요.');
  if (row.usedBytes != null) {
    if (row.coverage && row.coverage.partial) {
      const c = row.coverage;
      lines.push('부분 합계 · 최근 시간 ' + c.reporting + '/' + c.count + '개 서비스 관측, ' +
        '누적 미확인 ' + c.gaps + '개 서비스·시간. 실제 사용량이 더 클 수 있어 Billing 대조가 필요합니다.');
    }
    if (row.provider === 'supabase' && row.start % 3600000 !== 0) {
      lines.push('첫 1시간에 이전 주기 일부가 포함될 수 있는 상한 추정치입니다.');
    }
    lines.push('집계 주기 ' + quotaTime_(row.start) + ' ~ ' + quotaTime_(row.end));
    lines.push((row.valid ? '' : '마지막 유효값 ') + quotaTime_(row.at) + ' / ' +
      level[row.level] + ' / ' + gb(row.usedBytes) + ' (한도 5 GB), 잔여 ' + gb(row.remainingBytes));
    if (row.valid && row.reasons.length) {
      lines.push(row.reasons.map(x => reason[x] || x.slice(5) + '% 도달').join(' · '));
    }
    if (row.dailyBytes != null) lines.push('하루 환산 ' + (row.dailyBytes / 1e6).toFixed(1) + ' MB');
    if (row.projectedBytes != null) lines.push('주기 말 예상 ' + gb(row.projectedBytes));
    if (row.exhaustAt != null) lines.push('소진 예상 ' + quotaTime_(row.exhaustAt));
    if (row.valid && row.level !== 'normal') lines.push('공급자 화면에서 누적량과 급증 원인을 확인하세요.');
  }
  return lines.join('\n');
}

function quotaMail_(cfg, title, lines) {
  try {
    if (MailApp.getRemainingDailyQuota() < 1) throw new Error();
    MailApp.sendEmail(cfg.ALERT_TO, '[오늘, 공유함] 전송량 ' + title,
      lines.join('\n\n') + '\n\n공급자 집계가 늦어질 수 있습니다. 과금과 차단 설정은 변경하지 않습니다.');
  } catch (_) { throw new Error('MAIL_FAILED'); }
}
