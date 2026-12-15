import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

const backend = process.env.GET_BACKEND_URL || 'http://127.0.0.1:8680'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) },
  },
  server: {
    port: Number(process.env.GET_WEB_PORT || 5673),
    host: '0.0.0.0',
    proxy: {
      '/api': { target: backend, changeOrigin: true, ws: false },
    },
  },
  build: {
    chunkSizeWarningLimit: 1500,
  },
})
