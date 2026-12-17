import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'
import { authBffPlugin } from './server/authBffPlugin'

const GATEWAY_TARGET = process.env.LINGCANVAS_GATEWAY_URL || 'http://127.0.0.1:16085'
const ROOT_DIR = fileURLToPath(new URL('.', import.meta.url))

export default defineConfig(({ command }) => ({
  ...(command === 'build' ? { envDir: false, envPrefix: [] } : {}),
  plugins: [
    vue(),
    authBffPlugin({
      gatewayTarget: GATEWAY_TARGET,
      rootDir: ROOT_DIR
    })
  ],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url))
    }
  },
  server: {
    port: 5173,
    host: '127.0.0.1',
    proxy: {
      '/api': {
        target: GATEWAY_TARGET,
        changeOrigin: true
      },
      '/lingcanvas': {
        target: GATEWAY_TARGET,
        changeOrigin: true
      }
    }
  },
  preview: {
    port: 4173,
    host: '127.0.0.1',
    proxy: {
      '/api': {
        target: GATEWAY_TARGET,
        changeOrigin: true
      },
      '/lingcanvas': {
        target: GATEWAY_TARGET,
        changeOrigin: true
      }
    }
  }
}))
