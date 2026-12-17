<script setup>
import { computed, ref } from 'vue';
import { CircleCheck, Clock, LoaderCircle, CircleX } from 'lucide-vue-next';
import { useRoute } from 'vue-router';
import { me, now, online, tick, requireUser, say } from './store';
import { money, countdown } from './model';
import Modal from './Modal.vue';
const route = useRoute();
const o = computed(() => me.value?.orders.find((v) => v.id === route.params.id));
const cancel = ref(false);
const notes = {
  建单中: '正在创建订单，请稍候',
  等待付款: '演示支付，不会真实扣款',
  核对支付中: '正在核对支付结果，请勿重复付款',
  确认到账中: '支付成功，算力到账中，请勿重复付款',
  已到账: '算力已到账，返回创作后可继续编辑',
  确认关闭中: '正在确认订单状态，请稍候',
  已关闭: '订单已关闭，本次未扣款',
};
function act(action) {
  cancel.value = false;
  if (!online()) return;
  tick();
  const order = o.value;
  if (!order) return;
  if (action === '刷新') {
    if (order.status !== '核对支付中') return say('已刷新进度');
  } else if (order.status !== '等待付款') return;
  order.status =
    action === '取消'
      ? '确认关闭中'
      : action === '付款' && order.mode === '支付未知'
        ? '核对支付中'
        : '确认到账中';
  order.changed = Date.now();
}
</script>
<template>
  <section v-if="o" class="card receipt stack">
    <div class="empty">
      <CircleCheck v-if="o.status === '已到账'" />
      <CircleX v-else-if="o.status === '已关闭'" />
      <Clock v-else-if="o.status === '等待付款'" />
      <LoaderCircle class="spin" v-else />
      <h1>{{ o.status === '已到账' ? o.points + ' 点已到账' : o.status }}</h1>
      <p>{{ notes[o.status] }}</p>
      <b v-if="o.status === '等待付款'">剩余付款时间 {{ countdown(o.expires - now) }}</b>
    </div>
    <div class="row">
      应付金额
      <h2>{{ money(o.price) }}</h2>
    </div>
    <div class="row">
      获得算力
      <b>{{ o.name }} · {{ o.points }} 点</b>
    </div>
    <small>购买号 {{ o.id }}</small>
    <small v-if="o.status !== '建单中'">订单号 {{ o.orderNo }}</small>
    <RouterLink v-if="o.status === '已到账'" class="primary" to="/create">返回创作</RouterLink>
    <RouterLink v-else-if="o.status === '已关闭'" class="primary" to="/credits">返回套餐</RouterLink>
    <template v-else-if="o.status === '等待付款'">
      <button class="primary" @click="act('付款')">模拟支付 {{ money(o.price) }}</button>
      <button class="link muted" @click="cancel = true">取消订单</button>
    </template>
    <button v-else class="secondary" @click="act('刷新')">刷新进度</button>
    <RouterLink class="link" to="/credits?tab=history">本机最近购买</RouterLink>
    <Modal v-if="cancel && o.status === '等待付款'" title="取消该订单？" @close="cancel = false">
      <p>取消后需重新选择套餐。</p>
      <button class="primary" @click="act('取消')">确认取消</button>
    </Modal>
  </section>
  <div v-else class="empty card">
    <p>当前账号未找到该购买记录</p>
    <button v-if="!me" class="primary" @click="requireUser('登录后查看购买进度')">登录</button>
    <RouterLink to="/credits" class="link">返回算力中心</RouterLink>
  </div>
</template>
