// Loaded only by the standalone public guide. No requests to Google before opt-in.
(() => {
  if (location.origin !== 'https://oneul-shareroom-guide.dev-miniberry.workers.dev'
      || !['/', '/daily', '/study'].includes(location.pathname)) return;
  if (document.documentElement.dataset.skipAnalytics === 'true' ||
      new URLSearchParams(location.search).get('no_analytics') === '1' ||
      new URL(document.querySelector('[data-start]').href).searchParams.get('utm_source') === 'blackmango') return;
  const id = 'G-M207PYS2GS';
  const preference = 'guide-analytics-v1';
  const disabled = 'ga-disable-' + id;
  const protectedMode = navigator.doNotTrack === '1' || navigator.globalPrivacyControl === true;
  const panel = document.querySelector('#analytics');
  const settings = document.querySelector('#analytics-settings');
  const status = panel.querySelector('[role=status]');
  const start = document.querySelector('[data-start]');
  let loaded = false;
  let choice;
  try { choice = localStorage.getItem(preference); } catch { /* session-only choice */ }

  function gtag() { window.dataLayer.push(arguments); }
  function enable() {
    window[disabled] = false;
    if (loaded) {
      gtag('consent', 'update', {analytics_storage:'granted'});
      return;
    }
    loaded = true;
    // guide.js has already mapped referrers to a small set of source labels.
    const source = new URL(start.href).searchParams.get('utm_source');
    const page = { page_location: location.origin + location.pathname, page_referrer: '',
      page_title: document.title, campaign_source: source, campaign_medium: source === 'discord' ? 'social' : 'referral' };
    // Keep just the known Discord label for reloads or opening the guide in an external browser.
    const path = location.pathname + (source === 'discord' ? '?utm_source=discord' : '');
    if (location.search || location.hash || source === 'discord') history.replaceState(null, '', path);
    window.dataLayer = window.dataLayer || [];
    gtag('consent', 'default', { analytics_storage:'granted', ad_storage:'denied',
      ad_user_data:'denied', ad_personalization:'denied' });
    gtag('js', new Date());
    gtag('config', id, { ...page, send_page_view:false, allow_google_signals:false,
      allow_ad_personalization_signals:false, cookie_domain:'none', cookie_expires:2592000,
      cookie_update:false, cookie_flags:'SameSite=Lax;Secure' });
    gtag('event', 'page_view', page);
    start.addEventListener('click', () => {
      if (!window[disabled]) gtag('event', 'planner_start', page);
    });
    const script = document.createElement('script');
    script.async = true;
    script.referrerPolicy = 'no-referrer';
    script.src = 'https://www.googletagmanager.com/gtag/js?id=' + id;
    document.head.append(script);
  }
  function apply() {
    const allowed = !protectedMode && choice === 'yes';
    settings.hidden = false;
    settings.querySelector('span').textContent = allowed ? '허용됨' : '꺼짐';
    panel.querySelector('[value=no]').textContent = allowed ? '허용 철회' : '거절';
    status.textContent = protectedMode ? '브라우저의 추적 방지 설정으로 꺼져 있어요.'
      : allowed ? '분석을 허용했어요. 언제든 철회할 수 있어요.'
      : choice ? '분석을 허용하지 않았어요.' : '거절해도 모든 기능을 쓸 수 있어요.';
    for (const button of panel.querySelectorAll('.choices button')) {
      button.disabled = protectedMode || button.value === choice;
    }
    if (allowed) return enable();
    window[disabled] = true;
    if (loaded) gtag('consent', 'update', {analytics_storage:'denied'});
    for (const name of ['_ga', '_ga_' + id.slice(2)]) {
      document.cookie = name + '=; Path=/; Max-Age=0; Secure; SameSite=Lax';
    }
  }
  settings.addEventListener('click', () => panel.showModal());
  panel.querySelector('.choices').addEventListener('click', event => {
    if (protectedMode || event.target.tagName !== 'BUTTON') return;
    choice = event.target.value;
    try { localStorage.setItem(preference,choice); } catch { /* current page only */ }
    apply();
    panel.close();
  });
  window.addEventListener('storage', event => {
    if (event.key === preference || event.key === null) {
      panel.close();
      choice = event.newValue;
      apply();
    }
  });
  apply();
  // The interactive introduction is usable immediately. Its footer opens settings.
  if (location.pathname !== '/' && !protectedMode && !choice) panel.showModal();
})();
