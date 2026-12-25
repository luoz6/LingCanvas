<script setup lang="ts">
import { computed } from 'vue'
import { shellTransition } from '@/utils/viewTransition'

const visible = computed(() => shellTransition.phase !== 'idle')
const veilStyle = computed(() => ({
  '--ox': `${shellTransition.originX}%`,
  '--oy': `${shellTransition.originY}%`
}))
</script>

<template>
  <Teleport to="body">
    <div
      v-if="visible"
      class="spatial-veil"
      :class="[`phase-${shellTransition.phase}`, shellTransition.direction ? `dir-${shellTransition.direction}` : '']"
      :style="veilStyle"
      aria-hidden="true"
    >
      <div class="spatial-veil-surface" />
      <div class="spatial-veil-glow" />
    </div>
  </Teleport>
</template>

<style scoped>
.spatial-veil {
  position: fixed;
  inset: 0;
  z-index: 9999;
  pointer-events: auto;
  overflow: hidden;
  isolation: isolate;
}

.spatial-veil.phase-revealing {
  pointer-events: none;
}

/* Pure warm-alabaster optical bridge (zero text, zero interruption, 100% opaque at swap) */
.spatial-veil-surface {
  position: absolute;
  inset: 0;
  background: radial-gradient(
    115% 95% at var(--ox, 50%) var(--oy, 46%),
    #ffffff 0%,
    #fbfaf7 54%,
    #f6f3eb 100%
  );
  will-change: opacity, transform;
}

/* Whisper-soft ambient light bloom centered at pointer origin */
.spatial-veil-glow {
  position: absolute;
  inset: 0;
  background: radial-gradient(
    520px circle at var(--ox, 50%) var(--oy, 46%),
    rgba(255, 255, 255, 0.9),
    rgba(251, 250, 247, 0) 70%
  );
  pointer-events: none;
  will-change: opacity, transform;
}

.phase-covering .spatial-veil-surface {
  animation: veil-in 210ms cubic-bezier(0.32, 0, 0.2, 1) forwards;
}

.phase-covering .spatial-veil-glow {
  animation: veil-glow-in 210ms var(--ease-out) forwards;
}

.phase-holding .spatial-veil-surface {
  opacity: 1;
}

.phase-holding .spatial-veil-glow {
  opacity: 0.7;
}

.phase-revealing .spatial-veil-surface {
  animation: veil-out 320ms var(--ease-out) forwards;
}

.phase-revealing .spatial-veil-glow {
  animation: veil-glow-out 300ms var(--ease-out) forwards;
}

@keyframes veil-in {
  from {
    opacity: 0;
  }
  to {
    opacity: 1;
  }
}

@keyframes veil-out {
  from {
    opacity: 1;
  }
  to {
    opacity: 0;
  }
}

@keyframes veil-glow-in {
  from {
    opacity: 0;
    transform: scale(0.86);
  }
  to {
    opacity: 0.7;
    transform: scale(1.06);
  }
}

@keyframes veil-glow-out {
  from {
    opacity: 0.7;
    transform: scale(1.06);
  }
  to {
    opacity: 0;
    transform: scale(1.18);
  }
}

@media (prefers-reduced-motion: reduce) {
  .spatial-veil {
    display: none;
  }
}
</style>
