<script setup lang="ts">
import BusinessShell from '@/components/BusinessShell.vue'
</script>

<template>
  <BusinessShell v-if="$route.matched.length" />
</template>
