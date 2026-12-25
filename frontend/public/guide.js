// Transfer only a known source label on navigation, never a referring URL or visitor ID.
(() => {
  const roots = {
    blackmango: ['mangomarket.ai.kr'], gemini: ['gemini.google.com'], google: ['google.com','google.co.kr'], naver: ['naver.com'],
    chatgpt: ['chatgpt.com','chat.openai.com'], bing: ['bing.com'], github: ['github.com'],
    perplexity: ['perplexity.ai'], claude: ['claude.ai'], copilot: ['copilot.microsoft.com'],
    discord: ['discord.com','discord.gg','discordapp.com'],
    social: ['kakao.com','instagram.com','facebook.com','x.com','t.co','threads.com'],
  };
  const params = new URLSearchParams(location.search);
  const origin = document.referrer && new URL(document.referrer).hostname.replace(/\.$/, '');
  const excluded = params.get('no_analytics') === '1'
    || params.getAll('utm_source').some(value => value.trim().toLowerCase() === 'blackmango')
    || roots.blackmango.some(root => origin === root || origin.endsWith('.' + root));
  if (excluded) {
    // Keep only an opt-out flag across guide navigation, refresh and app handoff.
    document.documentElement.dataset.skipAnalytics = 'true';
    document.querySelectorAll('a[href]').forEach(link => {
      const url = new URL(link.href);
      if (link.hasAttribute('data-start') || url.origin === location.origin) {
        url.searchParams.delete('utm_source');
        url.searchParams.set('no_analytics','1');
        link.href = url.href;
      }
    });
    if (location.protocol === 'https:') history.replaceState(null, '', location.pathname + '?no_analytics=1' + location.hash);
    return;
  }
  let source = params.get('utm_source')?.toLowerCase();
  if (source === 'chatgpt.com') source = 'chatgpt';
  if (!Object.hasOwn(roots, source) && source !== 'other') {
    if (!origin || origin === location.hostname) return;
    source = Object.keys(roots).find(key => roots[key].some(root =>
      origin === root || origin.endsWith('.' + root))) ?? 'other';
  }
  document.querySelectorAll('a[href]').forEach(link => {
    const url = new URL(link.href);
    if (link.hasAttribute('data-start') || url.origin === location.origin) {
      url.searchParams.set('utm_source',source);
      link.href = url.href;
    }
  });
})();
