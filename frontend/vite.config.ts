import react from '@vitejs/plugin-react';
import { minifySync } from 'rolldown/experimental';
import { readFileSync, readdirSync } from 'node:fs';
import { createElement } from 'react';
import { renderToString } from 'react-dom/server';
import { defineConfig } from 'vite';
import { GuestHome } from './src/LoginPage.tsx';

const springProxy = {
  target: 'http://127.0.0.1:8080',
  changeOrigin: false,
};

// These two local illustrations have no whitespace-sensitive text runs.
// Keep quotes, fragments, markup and non-ASCII text escaped in the HTML.
function inlineArtwork(file: string) {
  // The surrounding HTML images already provide their accessible names.
  const svg = readFileSync(file, 'utf8').trim().replace(/>\s+</g, '><')
    .replace(/<title>[^<]*<\/title>/g, '').replace(/ (?:role|aria-label)="[^"]*"/g, '');
  const data = encodeURIComponent(svg).replace(/%(?:20|2C|2F|3A|3D)/g, decodeURIComponent);
  return 'data:image/svg+xml;charset=utf-8,' + data;
}

export default defineConfig({
  plugins: [react(), {
    name: 'camera-model',
    apply: 'build',
    generateBundle() {
      const dir = 'node_modules/@mediapipe/selfie_segmentation/';
      for (const name of readdirSync(dir).filter(n => n.startsWith('selfie_segmentation'))) {
        this.emitFile({ type: 'asset', fileName: 'camera-v1/' + name, source: readFileSync(dir + name) });
      }
    },
  }, {
    name: 'public-login-template',
    apply: 'build',
    transformIndexHtml(html, ctx) {
      if (ctx.path !== '/index.html') return html;
      const logo = 'data:image/png;base64,' + readFileSync('src/assets/google-g.png').toString('base64');
      const landscape = inlineArtwork('public/icons/about-hills.svg');
      const brand = inlineArtwork('public/icons/wordmark.svg');
      // Image hints belong to the live document, never to the inert guest template.
      const guest = renderToString(createElement(GuestHome, { logo, landscape })).replace(/<link\b[^>]*>/g, '');
      // The first paint and the hydrated header use exactly the same image.
      // Neither should wait for an icon request behind the application modules.
      // Strip indentation in the static shell before appending the React tree.
      // Keep inline spaces and all of React's text boundaries intact.
      return html.replace(/<head>[\s\S]*?<\/head>/, head =>
        head.replace(/<!--[\s\S]*?-->/g, '').replace(/>\s+</g, '><'))
        .replace(/<script>([\s\S]*?)<\/script>/, (_, code: string) => {
        if (!code.includes('window.takeOpeningSession')) throw new Error('Missing opening script');
        const result = minifySync('opening.js', code);
        if (result.errors.length || !result.code) throw new Error('Could not minify opening script');
        return '<script>' + result.code.replace(/<\/script/gi, '<\\/script') + '</script>';
      }).replace(/>\s*\n\s*</g, '><')
        .replace('</body>', () => '<template id="guest-home">' + guest + '</template></body>')
        .replaceAll('src="/icons/wordmark.svg"', () => 'src="' + brand + '"');
    },
  }],
  build: {
    rolldownOptions: { input: ['index.html', 'demo.html'] },
  },
  server: {
    host: 'localhost',
    port: 5173,
    strictPort: true,
    proxy: {
      '^/api(?:/|\\?|$)': { ...springProxy, ws: true },
      '^/oauth2(?:/|\\?|$)': springProxy,
      '^/login/oauth2(?:/|\\?|$)': springProxy,
    },
  },
});
