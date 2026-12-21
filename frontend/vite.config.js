import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'

// The dev server forwards /api to the backend, so the browser only ever talks to this origin and api.js needs no
// host. The target is a dev-only default; point it elsewhere with VITE_DEV_API_TARGET (it holds no secret).
// strictPort: fail instead of silently moving to another port, because the backend's CORS config (still used when
// the API is called cross-origin, e.g. with VITE_API_BASE_URL) only allows http://localhost:5173.
export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      '/api': process.env.VITE_DEV_API_TARGET ?? 'http://localhost:8080',
    },
  },
  // Vitest reuses this config: same plugins and module resolution as the real build
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.js'],
  },
})
