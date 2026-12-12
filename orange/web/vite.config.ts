import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

// Served by orange under /app/ (AppPageConfig); `npm run dev` proxies the API to a local orange.
export default defineConfig({
  base: '/app/',
  plugins: [react()],
  build: { outDir: 'dist', emptyOutDir: true, sourcemap: false },
  server: { proxy: { '/app/api': { target: 'http://localhost:8080', changeOrigin: false } } },
  test: { environment: 'jsdom', include: ['src/**/*.test.{ts,tsx}'], restoreMocks: true },
});
