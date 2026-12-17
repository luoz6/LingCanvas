export const tools = [
  {
    title: '灵感插画',
    desc: '描绘角色、风景和想象中的世界',
    hint: '描述主体、环境和画风',
    example: '晴朗的山谷里，红顶小屋依偎在松林旁，远处是雪山和碧蓝的湖水，明亮的手绘插画风格。',
  },
  {
    title: '商品场景',
    desc: '为商品搭配背景、材质和自然光线',
    hint: '描述商品、背景和光线',
    example: '白色陶瓷咖啡杯放在胡桃木桌面，午后阳光从侧面照入，米色墙上落下斑驳的树影。',
  },
]
export const packs = [
  { name: '轻享包', points: 100, price: 990 },
  { name: '进阶包', points: 350, price: 2990 },
  { name: '畅享包', points: 900, price: 6990 },
]
export const money = (n) => '¥' + (n / 100).toFixed(2)
export const date = (n) =>
  new Date(n).toLocaleString('zh-CN', {
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  })
export function countdown(ms) {
  const s = Math.max(0, Math.ceil(ms / 1000))
  return [Math.floor(s / 60), s % 60].map((x) => String(x).padStart(2, '0')).join(':')
}
export const id = () => crypto.randomUUID()
export const pending = (t) => ['排队中', '正在生成', '正在保存', '核对中'].includes(t.status)
export const account = () => ({
  orders: [],
  tasks: [],
  favorites: [],
  ledger: [],
  balance: 0,
  frozen: 0,
  spent: 0,
})
function entry(a, kind, points, ref, time) {
  a.ledger.unshift({ kind, points, ref, time })
  a.ledger.length = Math.min(a.ledger.length, 50)
}
export function submit(a, t) {
  if (a.tasks.some((x) => x.id === t.id) || a.balance < t.points) return false
  a.balance -= t.points
  a.frozen += t.points
  t.status = '排队中'
  a.tasks.unshift(t)
  entry(a, '冻结', t.points, t.id, t.time)
  return true
}
export function settle(a, t, status, time) {
  if (!pending(t)) return
  t.status = status
  a.frozen -= t.points
  if (status === '已完成') {
    a.spent += t.points
    t.review = '未提交'
    t.version = 0
    entry(a, '消费', t.points, t.id, time)
  } else {
    a.balance += t.points
    entry(a, '解冻', t.points, t.id, time)
  }
}
// Derive progress from absolute times so navigation and reloads never restart the clock.
export function advance(a, now) {
  for (const o of a.orders) {
    if (o.status === '建单中' && now >= o.time + 1000) o.status = '等待付款'
    if (o.status === '等待付款' && now >= o.expires) {
      o.status = '确认关闭中'
      o.changed = o.expires
    }
    if (o.status === '确认关闭中' && now >= o.changed + 1600) {
      if (o.mode === '迟到支付') {
        o.status = '确认到账中'
        o.changed += 1600
      } else o.status = '已关闭'
    }
    if (o.status === '确认到账中' && now >= o.changed + 2200) {
      o.status = '已到账'
      a.balance += o.points
      entry(a, '到账', o.points, o.id, now)
    }
  }
  for (const t of a.tasks) {
    const elapsed = now - t.time
    if (!pending(t) || t.status === '核对中' || t.mode === '保持排队' || elapsed < 3000) continue
    if (elapsed < 5100) t.status = '正在生成'
    else if (t.mode === '核对中') t.status = '核对中'
    else if (t.mode === '失败') settle(a, t, '生成失败', now)
    else if (elapsed < 6400) t.status = '正在保存'
    else settle(a, t, '已完成', now)
  }
}
