import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

const springProxy = {
  target: 'http://127.0.0.1:8080',
  changeOrigin: false,
};

export default defineConfig({
  plugins: [react()],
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
