<script setup lang="ts">
import { defineAsyncComponent } from 'vue'
import { useRoute } from 'vue-router'

const BusinessShell = defineAsyncComponent(() => import('@/components/BusinessShell.vue'))
const route = useRoute()
</script>

<template>
  <RouterView v-if="route.meta.demo" />
  <BusinessShell v-else-if="route.matched.length" />
</template>
