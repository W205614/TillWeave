import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

const proxy = { '/api': process.env.TW_API_ORIGIN || 'http://127.0.0.1:8080' }
export default defineConfig({
  plugins: [vue()],
  build: { license: { fileName: 'licenses.txt' } },
  server: { proxy },
  preview: { proxy },
})
