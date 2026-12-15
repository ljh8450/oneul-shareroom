// Transfer only a known source label on navigation, never a referring URL or visitor ID.
(() => {
  const roots = {
    blackmango: ['mangomarket.ai.kr'], gemini: ['gemini.google.com'], google: ['google.com','google.co.kr'], naver: ['naver.com'],
    chatgpt: ['chatgpt.com','chat.openai.com'], bing: ['bing.com'], github: ['github.com'],
    perplexity: ['perplexity.ai'], claude: ['claude.ai'], copilot: ['copilot.microsoft.com'],
    social: ['kakao.com','instagram.com','facebook.com','x.com','t.co','threads.com'],
  };
  let source = new URLSearchParams(location.search).get('utm_source')?.toLowerCase();
  if (source === 'chatgpt.com') source = 'chatgpt';
  if (!Object.hasOwn(roots, source) && source !== 'other') {
    const origin = document.referrer && new URL(document.referrer).hostname;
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
