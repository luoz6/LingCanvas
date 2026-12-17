import { createAuthMiddleware, type AuthConfig } from './authMiddleware.ts'
import { existsSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { Plugin } from 'vite'

interface BffAuthOptions {
  gatewayTarget: string
  rootDir: string
}

function parseDotEnvFile(filePath: string): Record<string, string> {
  if (!existsSync(filePath)) return {}
  const parsed: Record<string, string> = {}
  const raw = readFileSync(filePath, 'utf8')
  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim()
    if (!trimmed || trimmed.startsWith('#')) continue
    const eqIndex = trimmed.indexOf('=')
    if (eqIndex <= 0) continue
    const key = trimmed.slice(0, eqIndex).trim()
    let val = trimmed.slice(eqIndex + 1).trim()
    if (
      (val.startsWith('"') && val.endsWith('"')) ||
      (val.startsWith("'") && val.endsWith("'"))
    ) {
      val = val.slice(1, -1)
    }
    parsed[key] = val
  }
  return parsed
}

function normalizePrivateKeyPem(raw: string): string {
  const cleaned = raw.replace(/\\n/g, '\n').trim()
  if (!cleaned) return ''
  if (cleaned.includes('-----BEGIN')) {
    return cleaned
  }
  const compact = cleaned.replace(/\s+/g, '')
  const lines = compact.match(/.{1,64}/g) ?? []
  return `-----BEGIN PRIVATE KEY-----\n${lines.join('\n')}\n-----END PRIVATE KEY-----`
}

function loadServerAuthConfig(options: BffAuthOptions): AuthConfig {
  // Server-only config. Never uses VITE_* prefix so secrets are never exposed to the browser bundle.
  const localEnv = {
    ...parseDotEnvFile(resolve(options.rootDir, '.env.bff')),
    ...parseDotEnvFile(resolve(options.rootDir, '.env.bff.local'))
  }
  const readVar = (name: string): string => process.env[name] || localEnv[name] || ''

  const channelCode = readVar('LINGCANVAS_CHANNEL_CODE').trim()
  const gatewayTarget = (readVar('LINGCANVAS_GATEWAY_URL') || options.gatewayTarget).replace(/\/+$/, '')

  let privateKeyRaw = readVar('LINGCANVAS_SIGN_PRIVATE_KEY')
  const keyPath = readVar('LINGCANVAS_SIGN_PRIVATE_KEY_PATH').trim()
  if (!privateKeyRaw && keyPath) {
    const absPath = resolve(options.rootDir, keyPath)
    if (existsSync(absPath)) {
      privateKeyRaw = readFileSync(absPath, 'utf8')
    }
  }

  return {
    channelCode,
    privateKeyPem: normalizePrivateKeyPem(privateKeyRaw),
    gatewayTarget
  }
}

export function authBffPlugin(options: BffAuthOptions): Plugin {
  const middleware = createAuthMiddleware(() => loadServerAuthConfig(options))
  return {
    name: 'lingcanvas-auth-bff',
    configureServer(server) {
      server.middlewares.use(middleware)
    },
    configurePreviewServer(server) {
      server.middlewares.use(middleware)
    }
  }
}
