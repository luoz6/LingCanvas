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

function formatShortTime(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  const m = d.getMonth() + 1
  const day = d.getDate()
  const hh = String(d.getHours()).padStart(2, '0')
  const min = String(d.getMinutes()).padStart(2, '0')
  return `${m}/${day} ${hh}:${min}`
}

export function formatTaskFailureReason(reason?: string | null): string {
  switch (reason) {
    case 'QUEUE_TIMEOUT':
      return '排队超时，算力已自动返还'
    case 'PROVIDER_REJECTED':
      return '渠道拒绝受理，算力已自动返还'
    case 'PROVIDER_FAILED':
      return '生成通道返回失败，算力已自动返还'
    case 'PROVIDER_CANCELLED':
      return '渠道取消了任务，算力已自动返还'
    case 'GENERATION_FAILED':
      return '生成过程异常，算力已自动返还'
    case 'DELIVERY_FAILED':
      return '图片交付失败，算力已自动返还'
    case 'VERIFICATION_TIMEOUT':
      return '结果核对超时，算力已自动返还'
    case 'UNKNOWN_FAILURE':
      return '生成未完成，算力已返还'
    default:
      return reason ? '生成未完成，算力已返还' : ''
  }
}

export function formatTaskDisplayTitle(task: {
  subjectSummary?: string | null
  styleLabel?: string | null
  templateTitle?: string | null
  appTitle?: string | null
  createdAt: string
}): string {
  const subject = task.subjectSummary?.trim()
  const style = task.styleLabel?.trim()
  const group = task.templateTitle?.trim() || task.appTitle?.trim()
  if (subject && style) return `${subject} · ${style}`
  if (subject) return subject
  if (style && group) return `${group} · ${style}`
  if (style) return style
  const shortTime = formatShortTime(task.createdAt)
  if (group) return shortTime ? `${group} · ${shortTime}` : group
  return shortTime ? `单图创作 · ${shortTime}` : '单图创作'
}

export function formatBatchDisplayTitle(batch: {
  subjectSummary?: string | null
  templateTitle?: string | null
  appTitle?: string | null
  createdAt: string
}): string {
  const subject = batch.subjectSummary?.trim()
  const group = batch.templateTitle?.trim() || batch.appTitle?.trim()
  if (subject) return subject
  const shortTime = formatShortTime(batch.createdAt)
  if (group) return shortTime ? `${group} · ${shortTime}` : group
  return shortTime ? `多风格批次 · ${shortTime}` : '多风格批次'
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

export function maskMobile(account: string): string {
  const trimmed = account.trim()
  if (/^\d{11}$/.test(trimmed)) {
    return `${trimmed.slice(0, 3)}****${trimmed.slice(7)}`
  }
  const at = trimmed.indexOf('@')
  if (at > 0) {
    const local = trimmed.slice(0, at)
    const domain = trimmed.slice(at)
    const prefix = local.slice(0, Math.min(2, local.length))
    return `${prefix}***${domain}`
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
