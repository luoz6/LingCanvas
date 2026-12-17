<script setup lang="ts">
import { computed, defineAsyncComponent } from 'vue'
import { useRoute } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { useCreationStore } from '@/stores/creation'

const route = useRoute()
const auth = useAuthStore()
const creation = useCreationStore()
const communityRecipe = computed(() => {
  const draft = creation.communityDraft
  return draft && draft.userId === auth.session?.userId ? draft.recipe : undefined
})
const SingleImage = defineAsyncComponent(() => import('./CreateView.vue'))
const Templates = defineAsyncComponent(() => import('./TemplateWorkbench.vue'))
const Recipe = defineAsyncComponent(() => import('@/components/RecipeEditor.vue'))
</script>

<template>
  <Recipe v-if="typeof route.query.sourceTaskId === 'string'" :task-id="route.query.sourceTaskId" />
  <Recipe v-else-if="route.query.remix === '1' && communityRecipe" :community-recipe="communityRecipe" />
  <main v-else-if="route.query.remix === '1'" class="page-container">
    <h1 class="page-title">同款草稿已失效</h1>
    <RouterLink to="/explore">返回灵感社区</RouterLink>
  </main>
  <Templates v-else-if="typeof route.query.templateId === 'string'" :template-id="route.query.templateId" />
  <SingleImage v-else />
</template>
