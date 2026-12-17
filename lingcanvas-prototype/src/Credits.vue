<script setup>
import { computed, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { Zap, ArrowRight, ChevronRight } from 'lucide-vue-next';
import { db, now, tab, me, sim, online, requireUser, request } from './store';
import { date, countdown, money, packs } from './model';
import Modal from './Modal.vue';
const route = useRoute(),
  router = useRouter();
const sections = { packs: '算力套餐', sale: '限时活动', history: '本机最近购买', ledger: '算力流水' };
const active = computed(() =>
  route.query.tab === 'sale' && sim.hideSale ? 'packs' : route.query.tab || 'packs',
);
const deals = computed(() =>
  [0, 1, 2].map((i) => {
    const start = db.value.start + [-600000, 900000, -600000][i];
    const pack = packs[i];
    const stock =
      [28, 60, 0][i] -
      Object.values(db.value.users)
        .flatMap((a) => a.orders)
        .filter((o) => o.sale === i && o.status !== '已关闭').length;
    return {
      ...pack,
      name: pack.name + ' · 限时',
      sale: i,
      price: [490, 1990, 4990][i],
      start,
      end: start + 7800000,
      stock,
    };
  }),
);
const chosen = ref(),
  error = ref(''),
  previous = ref(),
  original = ref();
const key = request();
const labels = {
  到账: '可用增加',
  冻结: '从可用转入冻结',
  消费: '从冻结中扣除',
  解冻: '从冻结返还可用',
};
function choose(item) {
  if (!requireUser('登录后可核对套餐并确认购买')) return;
  chosen.value = { ...item };
  error.value = '';
  original.value = null;
  previous.value = null;
}
watch(
  () => tab.phone,
  () => (chosen.value = null),
);
function buy() {
  const item = chosen.value;
  const requestId = key([tab.phone, item]);
  if (!online()) {
    error.value = '暂时无法确认结果，恢复网络后再试';
    return;
  }
  const orders = me.value.orders;
  if (orders.some((o) => o.id === requestId)) return router.push('/purchases/' + requestId);
  if (item.sale != null) {
    const old = orders.find((o) => o.sale === item.sale && o.status !== '已关闭');
    if (old?.status === '已到账' || sim.sale === '已购买') return (error.value = '你已购买过本场套餐');
    if (old || sim.sale === '已有订单') {
      original.value = old?.id;
      return (error.value = '已有订单正在处理');
    }
    if (sim.sale === '抢购繁忙') return (error.value = '当前抢购人数较多，请稍后再试');
    if (sim.sale === '售罄' || deals.value[item.sale].stock <= 0)
      return (error.value = '本场已售罄，请选择普通套餐');
    if (now.value >= item.end) return (error.value = '本场活动已结束');
  }
  if (sim.sale === '套餐调价') {
    previous.value = item.price;
    item.price += 100;
    sim.sale = '正常';
    return (error.value = '价格已更新，请确认后继续');
  }
  const time = Date.now();
  const mode = sim.order;
  const expires = time + (['快速过期', '迟到支付'].includes(mode) ? 10000 : 900000);
  orders.unshift({
    ...item,
    id: requestId,
    time,
    expires,
    mode,
    status: '建单中',
    orderNo: 'LC' + time,
  });
  router.push('/purchases/' + requestId);
  chosen.value = null;
}
</script>
<template>
  <h1>算力中心</h1>
  <section class="card summary">
    <div
      v-for="[name, k] in [
        ['可用算力', 'balance'],
        ['已冻结', 'frozen'],
        ['累计消费', 'spent'],
      ]"
      :key="k"
    >
      <p>{{ name }}</p>
      <strong>{{ !me || sim.loading ? '—' : me[k] }}</strong>
      点
    </div>
    <button v-if="!me" class="primary" @click="requireUser('登录后查看算力余额')">登录查看余额</button>
    <RouterLink v-else class="link" to="/create">
      返回创作
      <ArrowRight />
    </RouterLink>
  </section>
  <div class="tabs">
    <template v-for="(label, k) in sections" :key="k">
      <RouterLink
        v-if="k !== 'sale' || !sim.hideSale"
        :to="'/credits?tab=' + k"
        :class="{ active: active === k }"
      >
        {{ label }}
      </RouterLink>
    </template>
  </div>
  <div v-if="['packs', 'sale'].includes(active)" class="packs">
    <div v-for="item in active === 'sale' ? deals : packs" :key="item.name" class="card stack">
      <h2>
        <Zap />
        {{ item.name }}
      </h2>
      <div>
        <strong>{{ item.points }}</strong>
        点算力
      </div>
      <p v-if="item.sale != null">
        {{ date(item.start) }} 至 {{ date(item.end) }}
        <br />
        剩余 {{ item.stock }} 份
      </p>
      <p v-else>
        按每张 {{ sim.price ? 15 : 10 }} 点，可创作
        {{ Math.floor(item.points / (sim.price ? 15 : 10)) }} 张
      </p>
      <h2>{{ money(item.price) }}</h2>
      <button class="primary" v-if="item.sale == null" @click="choose(item)">选择套餐</button>
      <button
        v-else
        class="primary"
        :disabled="!item.stock || now < item.start || now >= item.end"
        @click="choose(item)"
      >
        {{
          !item.stock
            ? '已售罄'
            : now >= item.end
              ? '已结束'
              : now < item.start
                ? '距开始 ' + countdown(item.start - now)
                : '立即抢购'
        }}
      </button>
    </div>
  </div>
  <div v-else-if="!me" class="empty card">
    <button class="primary" @click="requireUser('登录后可查看' + sections[active])">登录查看</button>
  </div>
  <section v-else-if="active === 'history'" class="card list">
    <p>仅展示当前浏览器保留的购买记录，清理浏览器数据后将无法找回。</p>
    <RouterLink v-for="o in me.orders" :key="o.id" class="row" :to="'/purchases/' + o.id">
      <div>
        {{ o.name }} · {{ money(o.price) }}
        <small>{{ date(o.time) }}</small>
      </div>
      <span class="inline">
        {{ o.status }}
        <ChevronRight />
      </span>
    </RouterLink>
    <p v-if="!me.orders.length">本机暂无购买记录</p>
  </section>
  <section v-else class="card list">
    <p>最近 50 条变动 · 点击查看详情</p>
    <details v-for="l in me.ledger" :key="l.kind + l.ref">
      <summary>{{ l.kind }}　{{ labels[l.kind] }} {{ l.points }} 点</summary>
      <small>{{ date(l.time) }} · 关联业务号 {{ l.ref }}</small>
    </details>
    <p v-if="!me.ledger.length">暂无算力变动</p>
  </section>
  <Modal v-if="chosen" title="确认购买" @close="chosen = null">
    <div class="row">
      {{ chosen.name }}
      <b>{{ chosen.points }} 点</b>
    </div>
    <div class="row">
      实付金额
      <h2>
        <del v-if="previous">{{ money(previous) }}</del>
        {{ money(chosen.price) }}
      </h2>
    </div>
    <small>演示支付，不会真实扣款</small>
    <p v-if="error" role="alert" class="danger">{{ error }}</p>
    <RouterLink v-if="original" class="primary" :to="'/purchases/' + original">查看原订单</RouterLink>
    <RouterLink
      v-else-if="error.includes('售罄') || error.includes('已有') || error.includes('购买过')"
      class="primary"
      to="/credits"
      @click="chosen = null"
    >
      返回套餐
    </RouterLink>
    <button
      v-else-if="sim.offline"
      class="secondary"
      @click="
        sim.offline = false;
        error = '';
      "
    >
      恢复网络
    </button>
    <button v-else class="primary" @click="buy">确认购买 {{ money(chosen.price) }}</button>
  </Modal>
</template>
