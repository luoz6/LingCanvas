export const sourceLabels = {
  ILLUSTRATION: '说明示例',
  ISOLATED_TEST: '隔离实测',
  DEPLOYMENT_TEST: '目标主机实测'
} as const

export const services = ['Gateway', 'Pay', 'Order', 'Outbox', 'Creation', 'Provider'] as const
export const actionLabels = {
  PAYMENT_CONFIRMED: '模拟支付已确认',
  DELIVERY_ATTEMPT: '投递算力发放事件',
  DUPLICATE_IGNORED: '识别重复事件，账本没有新增记录',
  GRANT: '账本已发放算力',
  BATCH_ACCEPTED: '批次已受理，预留点数',
  TASK_ACCEPTED: '单图请求已受理',
  CLAIMED: '领取任务并占用槽位',
  CLAIM_MISSED: '槽位已占用，本次未领取',
  DELIVERED: '图片已交付，结算该图点数',
  FAILED_RELEASED: '生成失败，返还该图点数',
  RESULT_UNKNOWN: '上游结果待核对，槽位隔离',
  VERIFICATION_EXPIRED: '核对到期，返还用户点数，渠道成本待核对',
  LATE_RECEIPT: '收到迟到的成功回执，槽位已释放，渠道成本待复核',
} as const

export type Source = keyof typeof sourceLabels
type Unit = 'ms' | 'round'
type Kind = 'cases' | 'comparisons' | 'reports'
type Counts = [number, number, number]
export interface Balance { available: number; frozen: number; consumed: number }
export interface Entry { id: string; title: string; path: string; sha256: string }
export interface Manifest {
  schemaVersion: 1
  buildId: string
  generatedAt: string
  cases: Entry[]
  comparisons: Entry[]
  reports: Entry[]
}
export interface DemoEvent {
  seq: number
  at: number
  service: typeof services[number]
  action: keyof typeof actionLabels
  ref: string
  delta: Counts
}
export interface DemoCase {
  id: string
  source: Source
  unit: Unit
  initial: Balance
  events: DemoEvent[]
  assertions: Balance
  reportId: string | null
}
export interface Round {
  seq: number
  submitted: number
  completed: number
  throttled: number
  subject: 'B' | 'S' | null
  wait: number | null
}
export interface Variant {
  algorithm: 'FIFO' | 'FAIR' | 'FIXED' | 'AIMD'
  parameters: string
  rounds: Round[]
  summary: { completed: number; submitted: number; throttled: number; waitP95: number }
}
export interface Comparison {
  id: string
  source: Source
  unit: 'round'
  load: string
  variants: [Variant, Variant]
  reportId: string
}
export interface Report {
  id: string
  source: Source
  commit: string | null
  recordedAt: string | null
  environment: string
  workload: string
  commands: string[]
  samples: string[]
  metrics: string[]
  failures: string[]
  limitations: string[]
  verdict: 'VERIFIED' | 'UNVERIFIED'
}

function check(condition: unknown): asserts condition {
  if (!condition) throw new Error('演示文件校验失败')
}

function shape(value: unknown, keys: string): Record<string, unknown> {
  check(value && typeof value === 'object' && !Array.isArray(value))
  const fields = Object.keys(value)
  const expected = keys.split(' ')
  check(fields.length === expected.length && expected.every(key => Object.hasOwn(value, key)))
  return value as Record<string, unknown>
}

function list(value: unknown, min = 0): unknown[] {
  check(Array.isArray(value) && value.length >= min && value.length <= 256)
  return value
}

function text(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0 && value.length <= 1600
}

function id(value: unknown): value is string {
  return typeof value === 'string' && /^[a-z][a-z0-9-]{0,63}$/.test(value)
}

function timestamp(value: unknown): boolean {
  return typeof value === 'string' && /^\d{4}-\d{2}-\d{2}T\d\d:\d\d:\d\d(?:\.\d{3})?Z$/.test(value)
    && Number.isFinite(Date.parse(value))
}

function integer(value: unknown, min = 0): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= min && value <= 1_000_000_000
}

function balance(value: unknown): asserts value is Balance {
  const data = shape(value, 'available frozen consumed')
  check(Object.values(data).every(value => integer(value)))
}

export function parseManifest(value: unknown): Manifest {
  const data = shape(value, 'schemaVersion buildId generatedAt cases comparisons reports')
  check(data.schemaVersion === 1 && id(data.buildId) && timestamp(data.generatedAt))
  for (const kind of ['cases', 'comparisons', 'reports'] as const) {
    const seen = new Set<string>()
    for (const raw of list(data[kind], 1)) {
      const entry = shape(raw, 'id title path sha256')
      check(id(entry.id) && !seen.has(entry.id) && text(entry.title) && entry.path === `${kind}/${entry.id}.json`)
      check(typeof entry.sha256 === 'string' && /^[\da-f]{64}$/.test(entry.sha256))
      seen.add(entry.id)
    }
  }
  return value as Manifest
}

export function replay(demo: Pick<DemoCase, 'initial' | 'events'>, step: number): Balance {
  const result = { ...demo.initial }
  for (const { delta } of demo.events.slice(0, step)) {
    result.available += delta[0]
    result.frozen += delta[1]
    result.consumed += delta[2]
  }
  return result
}

function parseCase(value: unknown, entryId: string): DemoCase {
  const data = shape(value, 'id source unit initial events assertions reportId')
  check(data.id === entryId && typeof data.source === 'string' && Object.hasOwn(sourceLabels, data.source))
  check(data.unit === 'ms' || data.unit === 'round')
  check(data.reportId === null || id(data.reportId))
  balance(data.initial)
  balance(data.assertions)
  let previousAt = 0
  let available = data.initial.available
  let frozen = data.initial.frozen
  let consumed = data.initial.consumed
  for (const [index, raw] of list(data.events, 1).entries()) {
    const event = shape(raw, 'seq at service action ref delta')
    check(event.seq === index + 1 && integer(event.at, previousAt))
    check(services.some(service => service === event.service))
    check(typeof event.action === 'string' && Object.hasOwn(actionLabels, event.action))
    check(typeof event.ref === 'string' && /^[A-Z][0-9]{1,3}$/.test(event.ref))
    const delta = list(event.delta)
    check(delta.length === 3 && delta.every(amount => integer(amount, -1_000_000_000)))
    check(event.action === 'GRANT' ? delta[0] > 0 && delta[1] === 0 && delta[2] === 0 : delta[0] + delta[1] + delta[2] === 0)
    available += delta[0]
    frozen += delta[1]
    consumed += delta[2]
    check(integer(available) && integer(frozen) && integer(consumed))
    previousAt = event.at
  }
  check(available === data.assertions.available && frozen === data.assertions.frozen && consumed === data.assertions.consumed)
  return value as DemoCase
}

function parseComparison(value: unknown, entryId: string): Comparison {
  const data = shape(value, 'id source unit load variants reportId')
  check(data.id === entryId && typeof data.source === 'string' && Object.hasOwn(sourceLabels, data.source))
  check(data.unit === 'round' && text(data.load) && id(data.reportId))
  const variants = list(data.variants, 2)
  check(variants.length === 2)
  const algorithms: unknown[] = []
  for (const raw of variants) {
    const variant = shape(raw, 'algorithm parameters rounds summary')
    algorithms.push(variant.algorithm)
    check(text(variant.parameters))
    const counts = { submitted: 0, completed: 0, throttled: 0 }
    const waits: number[] = []
    const newOwnerMeasure = variant.algorithm === 'FIFO' || variant.algorithm === 'FAIR'
    for (const [index, rawRound] of list(variant.rounds, 1).entries()) {
      const round = shape(rawRound, 'seq submitted completed throttled subject wait')
      check(round.seq === index + 1 && integer(round.submitted) && integer(round.completed) && integer(round.throttled))
      check(round.submitted === round.completed + round.throttled)
      if (newOwnerMeasure) {
        check(round.submitted === 1 && round.completed === 1 && (round.subject === 'B' || round.subject === 'S'))
        check(round.subject === 'S' ? integer(round.wait) && round.wait <= index : round.wait === null)
        if (typeof round.wait === 'number') waits.push(round.wait)
      } else {
        check(round.subject === null && round.wait === null && round.submitted <= 4)
        for (let i = 0; i < round.completed; i++) waits.push(index)
      }
      counts.submitted += round.submitted
      counts.completed += round.completed
      counts.throttled += round.throttled
    }
    waits.sort((a, b) => a - b)
    const summary = shape(variant.summary, 'completed submitted throttled waitP95')
    check(waits.length && summary.waitP95 === waits[Math.ceil(waits.length * 0.95) - 1])
    check(summary.completed === counts.completed && summary.submitted === counts.submitted && summary.throttled === counts.throttled)
  }
  check((algorithms[0] === 'FIFO' && algorithms[1] === 'FAIR') || (algorithms[0] === 'FIXED' && algorithms[1] === 'AIMD'))
  const first = variants[0] as Variant
  const second = variants[1] as Variant
  if (first.algorithm === 'FIFO') {
    const arrivals = (variant: Variant) => variant.rounds.flatMap(round => round.wait === null ? [] : [round.seq - round.wait]).sort((a, b) => a - b)
    check(String(arrivals(first)) === String(arrivals(second)))
  }
  check(first.summary.completed === second.summary.completed)
  return value as Comparison
}

function parseReport(value: unknown, entryId: string): Report {
  const data = shape(value, 'id source commit recordedAt environment workload commands samples metrics failures limitations verdict')
  check(data.id === entryId && typeof data.source === 'string' && Object.hasOwn(sourceLabels, data.source))
  check(data.verdict === 'VERIFIED' || data.verdict === 'UNVERIFIED')
  const hasCommit = typeof data.commit === 'string' && /^[\da-f]{40}$/.test(data.commit)
  check(data.commit === null || hasCommit)
  check(data.recordedAt === null || timestamp(data.recordedAt))
  check(data.verdict === 'UNVERIFIED' || (hasCommit && timestamp(data.recordedAt) && data.source !== 'ILLUSTRATION'))
  check(text(data.environment) && text(data.workload))
  for (const field of ['commands', 'samples', 'metrics', 'failures', 'limitations']) {
    check(list(data[field], field === 'limitations' ? 1 : 0).every(text))
  }
  return value as Report
}

type Data = { cases: DemoCase; comparisons: Comparison; reports: Report }

export function parseEntry<K extends Kind>(manifest: Manifest, kind: K, entry: Entry, value: unknown): Data[K]
export function parseEntry(manifest: Manifest, kind: Kind, entry: Entry, value: unknown): Data[Kind] {
  if (kind === 'reports') return parseReport(value, entry.id)
  const result = kind === 'cases' ? parseCase(value, entry.id) : parseComparison(value, entry.id)
  check(result.reportId === null || manifest.reports.some(report => report.id === result.reportId))
  return result
}
