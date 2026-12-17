<script setup>
import { computed } from 'vue';
import { LoaderCircle, Info, ImageOff } from 'lucide-vue-next';
import { me, tick, say, sim, online, tab } from './store';
import { settle, pending } from './model';
const { task } = defineProps(['task']);
const message = computed(
  () =>
    ({
      排队中: '已冻结 ' + task.points + ' 点，可离开此页',
      正在生成: '稍后可从「任务与作品」找回结果',
      正在保存: '图片已生成，正在保存',
      核对中: '正在核对生成结果，算力暂时冻结，请勿重复提交',
    })[task.status] || '已返还 ' + task.points + ' 点',
);
function cancel() {
  if (!online()) return;
  tick();
  if (sim.lateCancel && task.status === '排队中') {
    task.mode = '正常';

    task.status = '正在生成';
  }
  if (task.status !== '排队中') return say('任务已开始，无法取消');
  settle(me.value, task, '已取消', Date.now());
}
function refresh() {
  if (!online()) return;
  if (['正常', '失败'].includes(sim.task) && ['保持排队', '核对中'].includes(task.mode))
    task.mode = sim.task;
  if (task.status === '核对中' && task.mode !== '核对中')
    settle(me.value, task, task.mode === '失败' ? '生成失败' : '已完成', Date.now());
  tick();
  say('已刷新任务状态');
}
</script>
<template>
  <div class="empty" aria-live="polite" v-if="task.status === '已完成'">
    <ImageOff />
    图片暂时加载失败
    <button class="secondary" @click="online() && (sim.broken = false)">重新加载图片</button>
  </div>
  <div v-else class="empty" aria-live="polite">
    <LoaderCircle class="spin" v-if="pending(task)" />
    <Info v-else />
    <h2>{{ task.status }}</h2>
    <p>{{ message }}</p>
    <div class="inline">
      <button v-if="task.status === '排队中'" class="secondary" @click="cancel">取消排队</button>
      <button v-if="pending(task)" class="link" @click="refresh">刷新进度</button>
      <RouterLink v-else to="/create" class="link" @click="tab.selected = ''">返回创作</RouterLink>
    </div>
  </div>
</template>
