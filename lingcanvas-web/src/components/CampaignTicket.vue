<script setup lang="ts">
import { computed } from 'vue'
import { PhArrowRight, PhLightning } from '@phosphor-icons/vue'
import type { CampaignViewModel } from '@/types/api'
import { formatCountdown, formatFenToYuan } from '@/utils/format'
import { useCatalogStore } from '@/stores/catalog'

const props = defineProps<{ offer: CampaignViewModel; compact?: boolean; overview?: boolean }>()
defineEmits<{ buy: [offer: CampaignViewModel] }>()

const catalog = useCatalogStore()
const upcoming = computed(() => props.offer.phase === 'UPCOMING')
const countdown = computed(() =>
  formatCountdown(Date.parse(upcoming.value ? props.offer.startAt : props.offer.endAt) - catalog.clockMs + 999)
)
const clockParts = computed(() => {
  const parts = countdown.value.split(':')
  return parts.length === 2 ? ['00', ...parts] : parts
})
const statusChip = computed(() => {
  if (props.offer.phase === 'PAUSED') return '暂时繁忙'
  if (props.offer.phase === 'SOLD_OUT') return '已售罄'
  if (upcoming.value) return '下场预告'
  return props.offer.originalPriceFen ? '限时特惠' : '限时抢购'
})
const displayTitle = computed(() => {
  const cleaned = props.offer.title
    .replace(/^限时.*?·\s*/, '')
    .replace(new RegExp(`[（(]\\s*${props.offer.credits}\\s*点\\s*[）)]$`), '')
    .trim()
  return cleaned ? `${props.offer.credits} 点算力 · ${cleaned}` : `${props.offer.credits} 点算力特惠`
})
const stockSummary = computed(() => {
  if (props.offer.phase === 'PAUSED') return '活动暂不可用，请稍后再试'
  if (props.offer.phase === 'SOLD_OUT') return '本场名额已用完，可选择常规套餐'
  if (upcoming.value) return '下一场尚未开始，可先选常规套餐'
  return `每人限购 1 份 · 剩余 ${props.offer.available} 份`
})
</script>

<template>
  <section class="ticket" :class="{ compact, overview }" aria-label="限时算力活动">
    <div class="ticket-pattern" aria-hidden="true" />

    <div v-if="overview" class="pitch overview-copy">
      <strong>
        <PhLightning weight="fill" :size="19" aria-hidden="true" />
        <span>{{ offer.originalPriceFen ? '算力限时特惠' : '算力限时活动' }}</span>
      </strong>
      <span>每人限购 1 份，名额以确认结果为准。</span>
    </div>

    <div v-else-if="compact" class="pitch">
      <div class="ticket-main-row">
        <span class="ticket-chip">{{ statusChip }}</span>
        <strong class="offer-title">{{ displayTitle }}</strong>
        <div class="price-line tabular-nums">
          <b>{{ formatFenToYuan(offer.priceFen) }}</b>
          <template v-if="offer.originalPriceFen">
            <s>{{ formatFenToYuan(offer.originalPriceFen) }}</s>
            <span class="save-badge">立省 {{ formatFenToYuan(offer.originalPriceFen - offer.priceFen) }}</span>
          </template>
        </div>
      </div>
    </div>

    <div v-else class="pitch">
      <div class="ticket-main-row">
        <span class="ticket-chip">{{ statusChip }}</span>
        <strong class="offer-title">{{ displayTitle }}</strong>
      </div>
      <div class="ticket-sub-row">
        <div class="price-line tabular-nums">
          <b>{{ formatFenToYuan(offer.priceFen) }}</b>
          <template v-if="offer.originalPriceFen">
            <s>{{ formatFenToYuan(offer.originalPriceFen) }}</s>
            <span class="save-badge">立省 {{ formatFenToYuan(offer.originalPriceFen - offer.priceFen) }}</span>
          </template>
        </div>
        <span class="sub-dot" aria-hidden="true">·</span>
        <small class="stock-line">{{ stockSummary }}</small>
      </div>
    </div>

    <div v-if="overview" class="overview-clock">
      <span>{{ offer.credits }} 点套餐 · {{ upcoming ? '距开始' : '距结束' }}</span>
      <time :aria-label="countdown" class="mono tabular-nums">
        <template v-for="(part, index) in clockParts" :key="index">
          <span v-if="index">:</span><b>{{ part }}</b>
        </template>
      </time>
    </div>

    <div v-else class="time-col">
      <div class="countdown-line">
        <span>{{ upcoming ? '距开始' : '距结束' }}</span>
        <time class="mono tabular-nums">{{ countdown }}</time>
      </div>
    </div>

    <div v-if="!overview" class="action">
      <RouterLink v-if="compact" class="btn ticket-cta" to="/credits?tab=campaigns">
        <span>查看活动</span>
        <PhArrowRight weight="bold" :size="14" />
      </RouterLink>
      <button
        v-else
        type="button"
        class="btn ticket-cta"
        :disabled="upcoming || offer.phase !== 'ACTIVE'"
        @click="$emit('buy', offer)"
      >
        {{ offer.phase === 'PAUSED' ? '暂停受理' : offer.phase === 'SOLD_OUT' ? '已售罄' : upcoming ? '即将开抢' : '立即抢购' }}
      </button>
    </div>
  </section>
</template>

<style scoped>
/* Proposal 1 Screen 09: Sleek Aligned Charcoal Promotional Strip */
.ticket {
  position: relative;
  isolation: isolate;
  overflow: hidden;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 15px 20px;
  margin-bottom: 16px;
  border-radius: 14px;
  color: #ffffff;
  background: #18181b;
  border: 1px solid rgba(255, 255, 255, 0.08);
  box-shadow: 0 4px 16px rgba(24, 24, 27, 0.09);
}

.ticket-pattern {
  display: none;
}

.pitch {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 5px;
}

.ticket-main-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.ticket-sub-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.sub-dot {
  color: #52525b;
  font-size: 12px;
}

.overview-copy {
  gap: 4px;
}

.overview-copy strong {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 16.5px;
  font-weight: 700;
  color: #ffffff;
}

.overview-copy > span,
.overview-clock > span {
  font-size: 12.5px;
  color: #a1a1aa;
}

.overview-clock {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-shrink: 0;
}

.overview-clock time {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 15px;
  font-weight: 700;
  color: #ffffff;
}

.overview-clock b {
  padding: 4px 7px;
  border-radius: 6px;
  background: rgba(255, 255, 255, 0.1);
  border: 1px solid rgba(255, 255, 255, 0.14);
}

.ticket-chip {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: 6px;
  background: #ecfdf5;
  color: #065f46;
  font-size: 11.5px;
  font-weight: 700;
  white-space: nowrap;
}

.offer-title {
  font-size: 14px;
  font-weight: 650;
  color: #ffffff;
  white-space: nowrap;
}

.price-line {
  display: inline-flex;
  align-items: baseline;
  gap: 7px;
  white-space: nowrap;
}

.price-line b {
  font-size: 19px;
  font-weight: 700;
  line-height: 1;
  letter-spacing: -0.02em;
  color: #ffffff;
}

.price-line s {
  font-size: 12.5px;
  color: #a1a1aa;
}

.save-badge {
  font-size: 12px;
  font-weight: 600;
  color: #6ee7b7;
}

.stock-line {
  font-size: 12px;
  color: #a1a1aa;
}

.time-col {
  flex-shrink: 0;
}

.countdown-line {
  display: inline-flex;
  align-items: baseline;
  gap: 6px;
  font-size: 12px;
  color: #a1a1aa;
  white-space: nowrap;
}

.countdown-line time {
  font-size: 14.5px;
  font-weight: 700;
  color: #ffffff;
  letter-spacing: 0.02em;
}

.action {
  flex-shrink: 0;
}

.ticket-cta {
  background: #ffffff;
  color: #18181b;
  border: 0;
  min-width: 96px;
  min-height: 34px;
  padding: 0 14px;
  font-size: 12.5px;
  font-weight: 700;
  border-radius: 9px;
  transition: background-color var(--transition-fast);
}

.ticket-cta:hover:not(:disabled) {
  background: #f4f4f5;
}

.ticket-cta:disabled {
  background: rgba(255, 255, 255, 0.16);
  color: #a1a1aa;
}

/* Compact Mode on Light Plaza */
.ticket.compact {
  padding: 12px 18px;
  margin-bottom: 0;
  border-radius: 13px;
}

.ticket.compact .price-line b {
  font-size: 17px;
}

@media (max-width: 820px) {
  .ticket {
    flex-direction: column;
    align-items: stretch;
    gap: 10px;
    padding: 14px 16px;
  }

  .overview-clock {
    justify-content: space-between;
  }

  .ticket-cta {
    width: 100%;
  }
}
</style>
