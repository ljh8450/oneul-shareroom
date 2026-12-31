import react from '@vitejs/plugin-react';
import { readFileSync } from 'node:fs';
import { createElement } from 'react';
import { renderToString } from 'react-dom/server';
import { defineConfig } from 'vite';
import { GuestHome } from './src/LoginPage.tsx';

const springProxy = {
  target: 'http://127.0.0.1:8080',
  changeOrigin: false,
};

export default defineConfig({
  plugins: [react(), {
    name: 'public-login-template',
    apply: 'build',
    transformIndexHtml(html, ctx) {
      if (ctx.path !== '/index.html') return html;
      const logo = 'data:image/png;base64,' + readFileSync('src/assets/google-g.png').toString('base64');
      const landscape = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(readFileSync('public/icons/about-hills.svg', 'utf8'));
      // Image hints belong to the live document, never to the inert guest template.
      const guest = renderToString(createElement(GuestHome, { logo, landscape })).replace(/<link\b[^>]*>/g, '');
      return html.replace('</body>', () => '<template id="guest-home">' + guest + '</template></body>');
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
