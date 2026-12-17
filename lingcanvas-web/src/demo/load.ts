import { parseEntry, parseManifest, type Manifest } from './schema'

const root = '/demo/v1/'

async function bytes(path: string, signal: AbortSignal): Promise<ArrayBuffer> {
  const response = await fetch(root + path, {
    signal, credentials: 'omit', redirect: 'error', headers: { Accept: 'application/json' }
  })
  if (!response.ok || !response.headers.get('content-type')?.includes('application/json')) {
    throw new Error('演示文件不可用')
  }
  const result = await response.arrayBuffer()
  if (result.byteLength > 256 * 1024) throw new Error('演示文件过大')
  return result
}

const decode = (body: ArrayBuffer): unknown => JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(body))

export async function loadManifest(signal: AbortSignal) {
  return parseManifest(decode(await bytes('manifest.json', signal)))
}

export async function loadEntry<K extends 'cases' | 'comparisons' | 'reports'>(
  manifest: Manifest, kind: K, id: string, signal: AbortSignal
) {
  const entry = manifest[kind].find(item => item.id === id)
  if (!entry) throw new Error('没有找到此演示记录')
  const body = await bytes(entry.path, signal)
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', body))
  const hex = Array.from(digest, byte => byte.toString(16).padStart(2, '0')).join('')
  if (hex !== entry.sha256) throw new Error('演示文件摘要不匹配')
  return parseEntry(manifest, kind, entry, decode(body))
}
