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
const countdown = computed(() => formatCountdown(
  Date.parse(upcoming.value ? props.offer.startAt : props.offer.endAt) - catalog.clockMs + 999))
const clockParts = computed(() => {
  const parts = countdown.value.split(':')
  return parts.length === 2 ? ['00', ...parts] : parts
})
</script>

<template>
  <section class="ticket" :class="{ compact, overview }" aria-label="限时算力活动">
    <div v-if="overview" class="pitch overview-copy">
      <strong><PhLightning weight="fill" :size="26" />{{ offer.originalPriceFen ? '算力限时特惠' : '算力限时活动' }}</strong>
      <span>每场每人限购 1 份，库存以实际下单为准。</span>
    </div>
    <div v-else class="pitch">
      <strong class="offer-title">
        <PhLightning weight="fill" :size="21" />
        {{ upcoming ? '下场预告' : offer.originalPriceFen ? '限时特惠' : '限时抢购' }}
        <span>{{ offer.credits }} 点算力</span>
      </strong>
      <div class="price-line tabular-nums">
        <b>{{ formatFenToYuan(offer.priceFen) }}</b>
        <template v-if="offer.originalPriceFen">
          <s>{{ formatFenToYuan(offer.originalPriceFen) }}</s>
          <strong>立省 {{ formatFenToYuan(offer.originalPriceFen - offer.priceFen) }}</strong>
        </template>
      </div>
    </div>
    <div v-if="overview" class="overview-clock">
      <span>{{ offer.credits }} 点套餐 · {{ upcoming ? '距开始' : '距结束' }}</span>
      <time :aria-label="countdown">
        <template v-for="(part, index) in clockParts" :key="index">
          <span v-if="index">:</span><b>{{ part }}</b>
        </template>
      </time>
    </div>
    <div v-else class="time">
      <div>{{ upcoming ? '距开始' : '距结束' }} <time class="tabular-nums">{{ countdown }}</time></div>
      <small>每人限购 1 份 · 剩余 {{ offer.available }} 份</small>
    </div>
    <div v-if="!overview" class="action">
      <RouterLink v-if="compact" class="btn" to="/credits?tab=campaigns">查看活动 <PhArrowRight weight="bold" /></RouterLink>
      <button v-else type="button" class="btn" :disabled="upcoming || offer.phase !== 'ACTIVE'" @click="$emit('buy', offer)">
        {{ offer.phase === 'PAUSED' ? '暂停受理' : upcoming ? '即将开抢' : '立即抢购' }}
      </button>
    </div>
  </section>
</template>

<style scoped>
.ticket {
  background: linear-gradient(90deg,#242050 2%,#30255ca8 35%,#20194929 48%,#211c54ed 68%,#211c54 100%),
    #252050 url('/inspiration/twilight.jpg') 75% 52% / cover;
  overflow: hidden; display:flex; align-items:center; color:white; border-radius: 19px;
  gap: 24px; padding: 0 30px; margin-bottom:22px;
}
.pitch { flex:1; padding:21px 0; }
.ticket:not(.compact) .pitch { min-height:123px; }
.overview-copy { display:flex; flex-direction:column; justify-content:center; gap:6px; }
.overview-copy strong { display:flex; align-items:center; gap:9px; font-size:26px; line-height:1.35; }
.overview-copy svg { color:#ffdc80; }
.overview-copy>span,.overview-clock>span { font-size:14px; color:#e6e0ff; }
.overview-clock { display:flex; flex-direction:column; align-items:center; gap:8px; }
.overview-clock time { display:flex; align-items:center; gap:7px; color:#ffdf93; font:600 22px/1 var(--font-mono); }
.overview-clock b {
  padding:8px; border-radius:8px;
  background:#ffffff14; box-shadow:inset 0 0 0 1px #ffffff24;
}
.offer-title,.price-line,.time>div { display:flex; align-items:center; gap:10px; }
.offer-title { font-size:18px; color:#ffdd87; }
.offer-title span { color:white; }
.price-line { margin-top:6px; flex-wrap:wrap; }
.price-line b { font-size:35px; font-weight:700; line-height:1.3; }
.price-line s { color:#ddd8f5; font-size:15px; }
.price-line strong { color:#6a2605; background:#ffe1a7; padding:3px 9px; border-radius:6px; font-size:13px; }
.time { font-size:14px; }
.time time { font: bold 23px/1.3 ui-monospace, Consolas, monospace; color:#ffe0a0; }
.time small { display:block; font-size:13px; margin-top:6px; color:#e6e0ff; }
.action { position:relative; align-self:stretch; display:grid; align-items:center; padding-left:28px; border-left:1px dashed #ffffff60; }
.action::before,.action::after { content:""; position:absolute; width:18px; height:18px; background:var(--bg-canvas); border-radius:50%; left:-10px; top:-9px; }
.action::after { top:auto; bottom:-9px; }
.action .btn { color:#452204; background:#ffda86; font-size:16px; font-weight:700; min-height:46px; min-width:148px; border:0; }
.action .btn:hover:not(:disabled) { background:#ffe9b2; }
.compact { background: #fff1d9; color:#542308; border:1px solid #ffe0ac; border-radius:15px; }
.compact .pitch { display:flex; align-items:center; gap:24px; padding:14px 0; }
.compact .offer-title,.compact .offer-title span,.compact .time time,.compact .price-line b { color:#922f08; }
.compact .price-line { margin:0; }
.compact .price-line b { font-size:25px; }
.compact .price-line s,.compact .time small { color:#744d3c; }
.compact .time time { font-size:18px; }
.compact .time small,.compact .action::before,.compact .action::after { display:none; }
.compact .action { border-color:#d9ac75; }
.compact .btn { min-height:38px; min-width:118px; font-size:14px; }
@media(max-width:980px) {
  .ticket { gap:14px; padding-inline:20px; background-position: 60% center; }
  .action { padding-left:16px; }
  .compact .pitch { display:block; }
  .compact .price-line { margin-top:5px; }
}
@media(max-width:760px) {
  .ticket { display:grid; grid-template-columns: 1fr auto; gap:12px 6px; padding:16px; background-size: auto 100%; background-position: 67% center; }
  .ticket:not(.compact) { background-image:linear-gradient(25deg,#221d55 12%,#251e51c9 55%,#24205026),url('/inspiration/twilight.jpg'); }
  .pitch { grid-column:1/-1; padding:0; }
  .ticket:not(.compact) .pitch { min-height:68px; }
  .ticket:not(.compact) .time,.overview-clock { min-height:49px; }
  .overview-copy strong { font-size:21px; }
  .overview-copy>span,.overview-clock>span { font-size:12px; }
  .overview-clock { grid-column:1/-1; flex-direction:row; justify-content:space-between; gap:4px; }
  .overview-clock time { font-size:17px; gap:3px; }
  .overview-clock b { padding:7px 5px; }
  .time time { font-size:18px; }
  .time small { font-size:12px; }
  .action { padding:0; border:0; }
  .action::before,.action::after { display:none; }
  .action .btn { min-width:0; font-size:14px; padding:0 13px; }
  .offer-title { font-size:16px; gap:6px; }
  .price-line b { font-size:28px; }
  .compact .pitch { padding:0; }
  .compact .action .btn { min-height:36px; }
}
@media(max-width:345px) {
  .overview-clock time { font-size:15px; }
  .overview-clock b { padding-inline:4px; }
}
</style>
