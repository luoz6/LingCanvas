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
/* V2 Calm Studio Soft-Emerald Offer Banner (zero harsh black strip) */
.ticket {
  position: relative;
  isolation: isolate;
  overflow: hidden;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  min-height: 76px;
  padding: 14px 18px;
  margin-bottom: 18px;
  border-radius: 16px;
  color: var(--text-primary);
  background: linear-gradient(110deg, #edf5f0 0%, #f5faf7 100%);
  border: 1px solid #d5e8dd;
  box-shadow: 0 2px 10px rgba(22, 115, 93, 0.05);
}

.ticket-pattern {
  display: none;
}

.pitch {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 4px;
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
  color: #93b0a2;
  font-size: 12px;
}

.overview-copy {
  gap: 3px;
}

.overview-copy strong {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 16px;
  font-weight: 700;
  color: #164e3f;
}

.overview-copy > span,
.overview-clock > span {
  font-size: 12.5px;
  color: #475a51;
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
  font-size: 14.5px;
  font-weight: 700;
  color: #164e3f;
}

.overview-clock b {
  padding: 4px 7px;
  border-radius: 7px;
  background: #ffffff;
  border: 1px solid #d5e8dd;
}

.ticket-chip {
  display: inline-flex;
  align-items: center;
  padding: 2px 9px;
  border-radius: var(--radius-pill);
  background: #ffffff;
  border: 1px solid #cbe2d5;
  color: #16735d;
  font-size: 11.5px;
  font-weight: 700;
  white-space: nowrap;
}

.offer-title {
  font-size: 14px;
  font-weight: 650;
  color: var(--text-primary);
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
  font-weight: 750;
  line-height: 1;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.price-line s {
  font-size: 12.5px;
  color: #6f7c75;
}

.save-badge {
  font-size: 12px;
  font-weight: 650;
  color: #16735d;
}

.stock-line {
  font-size: 12.5px;
  color: #475a51;
}

.time-col {
  flex-shrink: 0;
}

.countdown-line {
  display: inline-flex;
  align-items: baseline;
  gap: 6px;
  font-size: 12px;
  color: #475a51;
  white-space: nowrap;
}

.countdown-line time {
  font-size: 14.5px;
  font-weight: 700;
  color: #164e3f;
  letter-spacing: 0.02em;
}

.action {
  flex-shrink: 0;
}

.ticket-cta {
  background: var(--brand-primary);
  color: #ffffff;
  border: 0;
  min-width: 96px;
  min-height: 36px;
  padding: 0 15px;
  font-size: 12.5px;
  font-weight: 650;
  border-radius: 10px;
  transition: background-color var(--transition-fast), transform var(--transition-fast);
}

.ticket-cta:hover:not(:disabled) {
  background: var(--brand-hover);
}

.ticket-cta:disabled {
  background: #dce5e0;
  color: #6d7c74;
}

.ticket.compact {
  padding: 12px 16px;
  margin-bottom: 0;
  border-radius: 14px;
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
