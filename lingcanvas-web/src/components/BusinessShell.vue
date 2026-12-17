<script setup lang="ts">
import { onMounted, onScopeDispose, watch } from 'vue'
import AppTopBar from '@/components/AppTopBar.vue'
import MobileBottomNav from '@/components/MobileBottomNav.vue'
import LoginModal from '@/components/LoginModal.vue'
import ToastStack from '@/components/ToastStack.vue'
import { useAuthStore } from '@/stores/auth'
import { useCatalogStore } from '@/stores/catalog'
import { useInboxStore } from '@/stores/inbox'

const authStore = useAuthStore()
const catalogStore = useCatalogStore()
const inboxStore = useInboxStore()
watch(() => authStore.session,session => inboxStore.bind(!!session),{ flush: 'sync' })
onScopeDispose(() => inboxStore.bind(false))

onMounted(() => {
  authStore.init()
  inboxStore.bind(authStore.isLoggedIn)
  void catalogStore.loadAllPublicCatalog()
})
</script>

<template>
  <div class="app-shell">
    <AppTopBar />

    <div class="app-main">
      <RouterView />
    </div>

    <MobileBottomNav />
    <LoginModal />
    <ToastStack />
  </div>
</template>

<style scoped>
.app-shell {
  min-height: 100dvh;
  display: flex;
  flex-direction: column;
}

.app-main {
  flex: 1;
}
</style>
