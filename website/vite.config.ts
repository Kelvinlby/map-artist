import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// Builds the browser UI (src/web) into dist/web, which the server serves in production.
// In development, `npm run dev:web` serves the UI with hot reload and forwards /api to `npm run dev:server`.
export default defineConfig({
  root: 'src/web',
  plugins: [react()],
  build: {
    outDir: '../../dist/web',
    emptyOutDir: true,
  },
  server: {
    port: 5173,
    proxy: {
      '/api': `http://127.0.0.1:${process.env.PORT ?? 8787}`,
    },
  },
});
