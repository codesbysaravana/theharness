import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

const authTarget = process.env.VITE_AUTH_URL ?? 'http://localhost:8081';
const harnessTarget = process.env.VITE_HARNESS_URL ?? 'http://localhost:8082';

// https://vite.dev/config/
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/auth': {
        target: authTarget,
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/auth/, '')
      },
      '/api': {
        target: harnessTarget,
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/api/, '')
      }
    }
  }
});
