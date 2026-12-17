<script setup>
import { onMounted, onBeforeUnmount, ref } from 'vue';
import { X } from 'lucide-vue-next';
defineProps({ title: String });
const emit = defineEmits(['close']);
const box = ref();
const trigger = document.activeElement;
onMounted(() => box.value.showModal());
onBeforeUnmount(() => {
  box.value.close();
  trigger?.focus({ preventScroll: true });
});
</script>
<template>
  <dialog ref="box" :aria-label="title" @cancel.prevent="emit('close')" @click.self="emit('close')">
    <div class="dialog-body stack">
      <div class="row">
        <h2>{{ title }}</h2>
        <button class="icon" aria-label="关闭" @click="emit('close')"><X /></button>
      </div>
      <slot />
    </div>
  </dialog>
</template>
