<script setup lang="ts">
import { onMounted, onScopeDispose, watch } from 'vue'
import { useUiStore } from '@/stores/ui'
import AppTopBar from '@/components/AppTopBar.vue'
import MobileBottomNav from '@/components/MobileBottomNav.vue'
import LoginModal from '@/components/LoginModal.vue'
import ToastStack from '@/components/ToastStack.vue'
import { useAuthStore } from '@/stores/auth'
import { useCatalogStore } from '@/stores/catalog'
import { useInboxStore } from '@/stores/inbox'

const ui = useUiStore()
const showcase = import.meta.env.DEV && import.meta.env.MODE === 'showcase'
const authStore = useAuthStore()
const catalogStore = useCatalogStore()
const inboxStore = useInboxStore()
// Route components may request private artwork during setup or mount.
authStore.init()
watch(() => authStore.session,session => inboxStore.bind(!!session),{ flush: 'sync' })
if (showcase) watch(() => ui.loginModal.open, open => {
  if (!open) return
  ui.closeLoginModal()
  ui.pushToast('只读预览不支持登录，请在完整服务中体验。', 'neutral')
})
onScopeDispose(() => inboxStore.bind(false))

let timer: number
onScopeDispose(() => window.clearInterval(timer))
onMounted(() => {
  inboxStore.bind(authStore.isLoggedIn)
  catalogStore.refreshClock()
  timer = window.setInterval(() => catalogStore.refreshClock(), 1000)
  void catalogStore.loadAllPublicCatalog()
})
</script>

<template>
  <div class="app-shell">
    <div v-if="showcase" class="preview-note">只读预览 · 示例数据，登录、支付和生成已停用</div>
    <AppTopBar />

    <div class="app-main">
      <RouterView />
    </div>

    <MobileBottomNav />
    <LoginModal v-if="!showcase" />
    <ToastStack />
  </div>
</template>

<style scoped>
.preview-note { padding:6px 10px; text-align:center; background:#292554; color:white; font-size:13px; }
.app-shell {
  min-height: 100dvh;
  display: flex;
  flex-direction: column;
}

.app-main {
  flex: 1;
}
</style>
