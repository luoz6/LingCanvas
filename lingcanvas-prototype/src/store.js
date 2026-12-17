import { computed, reactive, ref, watch } from 'vue'
import { account, advance, id } from './model'
const key = 'lingcanvas.prototype.v1'
const blank = () => ({ phone: '', expired: '', app: 0, text: '', selected: '' })
export const tab = reactive(JSON.parse(sessionStorage.getItem(key)) || blank())
watch(tab, () => sessionStorage.setItem(key, JSON.stringify(tab)))
const defaults = () => ({
  task: '正常',
  order: '正常',
  sale: '正常',
  offline: false,
  price: false,
  unavailable: false,
  broken: false,
  conflict: false,
  loading: false,
  reject: false,
  lateCancel: false,
  hideSale: false,
})
export const sim = reactive(defaults())
export const now = ref(Date.now())
export const db = ref(JSON.parse(localStorage.getItem(key)) || { start: Date.now(), users: {} })
export const me = computed(() => db.value.users[tab.phone])
export const works = computed(() =>
  Object.values(db.value.users)
    .flatMap((a) => a.tasks)
    .filter((t) => t.status === '已完成'),
)
export const current = computed(() => me.value?.tasks.find((t) => t.id === tab.selected))
export const toast = ref('')
let timer
export function say(text) {
  toast.value = text
  clearTimeout(timer)
  timer = setTimeout(() => (toast.value = ''), 3300)
}
export function online() {
  if (!sim.offline && navigator.onLine) return true
  say('暂时无法确认结果，请恢复网络后重试')
  return false
}
export const login = ref('')
export function requireUser(reason) {
  if (me.value) return true
  login.value = reason
  return false
}
export function signIn(phone) {
  if (!online()) return
  if (tab.expired && phone !== tab.expired) Object.assign(tab, blank())
  tab.phone = phone
  tab.expired = ''
  db.value.users[phone] ??= account()
  login.value = ''
  say('登录成功')
}
export function exit(expire = false) {
  if (expire) {
    tab.expired = tab.phone
    tab.phone = ''
    login.value = '登录已过期，重新登录后可继续'
  } else Object.assign(tab, blank())
}
export function reset() {
  exit()
  Object.assign(sim, defaults())
  db.value = { start: Date.now(), users: {} }
  say('已重置本机演示数据')
}
export function tick() {
  now.value = Date.now()
  if (sim.offline || !navigator.onLine) return
  const others = me.value?.tasks.filter((t) => t.id !== tab.selected && t.status !== '已完成')
  for (const a of Object.values(db.value.users)) {
    advance(a, now.value)
    for (const t of a.tasks) {
      if (t.review === '审核中' && now.value >= t.reviewAt) {
        t.review = t.decision
        t.version++
      }
    }
  }
  const done = others?.find((t) => t.status === '已完成')
  if (done) notice.value = done.id
}
export const notice = ref('')
watch(
  () => tab.phone,
  () => (notice.value = ''),
)
watch(
  db,
  () => {
    const serialized = JSON.stringify(db.value)
    if (localStorage.getItem(key) !== serialized) localStorage.setItem(key, serialized)
  },
  { deep: true, immediate: true },
)
window.addEventListener('storage', (event) => {
  if (event.key !== key || !event.newValue) return
  if (event.newValue !== localStorage.getItem(key)) return
  db.value = JSON.parse(event.newValue)
  if (tab.phone && !me.value) exit()
})
setInterval(() => {
  if (!document.hidden) tick()
}, 500)
document.addEventListener('visibilitychange', () => {
  if (!document.hidden) tick()
})
tick()

// Reuse a request ID only while retrying an unchanged submission.
export function request() {
  let signature, requestId
  return (params) => {
    const next = JSON.stringify(params)
    if (signature !== next) {
      signature = next
      requestId = id()
    }
    return requestId
  }
}
