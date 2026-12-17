import { computed, onScopeDispose, ref } from 'vue'
import { defineStore } from 'pinia'
import { references } from '@/inspiration'
import { useUiStore } from './ui'

// Only public, bundled artwork IDs live here. Private assets and shared posts use the account API.
const key = 'lingcanvas.referenceFavorites.v1'
const byId = new Map(references.map(item => [item.id, item]))

function read(): string[] {
  try {
    const parsed: unknown = JSON.parse(localStorage.getItem(key) ?? '[]')
    return Array.isArray(parsed) ? [...new Set<string>(parsed.filter(id => byId.has(id)))] : []
  } catch {
    return []
  }
}

export const useReferenceFavorites = defineStore('referenceFavorites', () => {
  const ui = useUiStore()
  const ids = ref(read())
  const items = computed(() => ids.value.map(id => byId.get(id)!))
  const error = ref('')
  function sync(event: StorageEvent) {
    if (event.key === key || event.key === null) ids.value = read()
  }
  window.addEventListener('storage', sync)
  onScopeDispose(() => window.removeEventListener('storage', sync))

  function has(id: string) {
    return ids.value.includes(id)
  }

  function toggle(id: string) {
    if (!byId.has(id)) return
    const remove = has(id)
    const others = read().filter(saved => saved !== id)
    const next = remove ? others : [id, ...others]
    try {
      localStorage.setItem(key, JSON.stringify(next))
      ids.value = next
      error.value = ''
      ui.pushToast(remove ? '已取消收藏' : '已收藏到本机，可在「个人空间 · 收藏」查看', 'success')
    } catch {
      error.value = '无法更新收藏，请允许网站使用本地存储后重试。'
      ui.pushToast(error.value, 'danger')
    }
  }

  return { items, has, toggle, error }
})
