export function formatFenToYuan(fen: number): string {
  return `¥${(fen / 100).toFixed(2)}`
}

export function formatLocalDateTime(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const mm = String(d.getMonth() + 1).padStart(2, '0')
  const dd = String(d.getDate()).padStart(2, '0')
  const hh = String(d.getHours()).padStart(2, '0')
  const min = String(d.getMinutes()).padStart(2, '0')
  return `${d.getFullYear()}-${mm}-${dd} ${hh}:${min}`
}

export function formatWorkDisplayName(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return '作品'
  const m = d.getMonth() + 1
  const day = d.getDate()
  const hh = String(d.getHours()).padStart(2, '0')
  const min = String(d.getMinutes()).padStart(2, '0')
  return `${m} 月 ${day} 日 ${hh}:${min} · 作品`
}

export function formatSavedDate(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return '已收藏'
  return `${d.getMonth() + 1} 月 ${d.getDate()} 日收藏`
}

export function formatCountdown(remainingMs: number): string {
  const clamped = Math.max(0, Math.floor(remainingMs / 1000))
  const hours = Math.floor(clamped / 3600)
  const mins = Math.floor((clamped % 3600) / 60)
  const secs = clamped % 60
  if (hours > 0) {
    return `${String(hours).padStart(2, '0')}:${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`
  }
  return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`
}

export function maskMobile(mobile: string): string {
  const trimmed = mobile.trim()
  if (/^\d{11}$/.test(trimmed)) {
    return `${trimmed.slice(0, 3)}****${trimmed.slice(7)}`
  }
  return trimmed
}

export function createIdempotencyKey(prefix: 'PUR' | 'SEC' | 'TASK' | 'BATCH' | 'REVIEW' | 'OPS'): string {
  // Backend regex: [a-zA-Z0-9_-][a-zA-Z0-9._-]{0,95}
  const random =
    typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
      ? crypto.randomUUID().replace(/-/g, '')
      : `${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 12)}`
  return `${prefix}-${random}`.slice(0, 64)
}

export function extractShareToken(sharePath: string | null | undefined): string | null {
  if (!sharePath) return null
  const prefix = '/api/shared-assets/'
  if (sharePath.startsWith(prefix)) {
    const token = sharePath.slice(prefix.length).trim()
    return token || null
  }
  const parts = sharePath.split('/').filter(Boolean)
  return parts.length > 0 ? parts[parts.length - 1] : null
}

export function createShareUrl(token: string): string {
  if (typeof window !== 'undefined' && window.location?.origin) {
    return `${window.location.origin}/s/${token}`
  }
  return `/s/${token}`
}

export function triggerBlobDownload(blob: Blob, filename: string): void {
  const objectUrl = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = objectUrl
  link.download = filename
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  window.setTimeout(() => URL.revokeObjectURL(objectUrl), 1000)
}
