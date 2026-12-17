<script setup>
import { computed, ref, nextTick, watch } from 'vue';
import { useRouter } from 'vue-router';
import {
  Brush,
  Camera,
  Sparkles,
  ArrowRight,
  History,
  Maximize2,
  Image,
  ChevronDown,
  Box,
  Zap,
  Download,
  Share2,
  Plus,
  PenLine,
} from 'lucide-vue-next';
import { tab, current, me, sim, online, requireUser, request, say } from './store';
import { tools, submit } from './model';
import { hash, png } from './render';
import Modal from './Modal.vue';
import TaskState from './TaskState.vue';
const router = useRouter();
const app = computed(() => tools[tab.app]);
const price = computed(() => (sim.price ? 15 : 10));
const short = computed(() => me.value && me.value.balance < price.value);
const modal = ref(''),
  preview = ref(),
  busy = ref(false);
const needsQuote = ref(false);
watch(price, () => (needsQuote.value = true));
let key = request();
function example() {
  if (tab.text.trim() && !modal.value) {
    modal.value = '替换当前描述？';
    return;
  }
  tab.text = app.value.example;
  modal.value = '';
}
async function generate() {
  if (!requireUser('登录后查看报价，已为你保留画面描述')) return;
  if (sim.unavailable) return say('当前模型暂不可用，请稍后重试');
  if (needsQuote.value) {
    modal.value = '价格已更新';
    return;
  }
  if (short.value) return router.push('/credits');
  const params = [tab.phone, tab.text.trim(), tab.app, price.value];
  const task = {
    id: key(params),
    points: price.value,
    time: Date.now(),
    seed: hash(tab.text.trim()),
    mode: sim.task,
  };
  if (!online()) return;
  if (!submit(me.value, task)) return say('请刷新余额并重试');
  key = request();
  tab.selected = task.id;
  busy.value = true;
  setTimeout(() => (busy.value = false), 1200);
  await nextTick();
  if (innerWidth < 821) preview.value.scrollIntoView({ behavior: 'smooth', block: 'start' });
}
</script>
<template>
  <section class="studio">
    <div class="card editor stack">
      <label class="choose">
        <Camera v-if="tab.app" />
        <Brush v-else />
        <select v-model="tab.app" aria-label="创作工具" @change="tab.selected = ''">
          <option v-for="(tool, i) in tools" :key="i" :value="i">{{ tool.title }}</option>
        </select>
        <ChevronDown />
      </label>
      <div>
        <label for="prompt" class="inline">
          <PenLine />
          画面描述
        </label>
        <div class="prompt">
          <textarea
            id="prompt"
            v-model="tab.text"
            maxlength="2000"
            :placeholder="app.hint + '，例如：' + app.example"
          ></textarea>
          <div class="row">
            <button class="link" @click="example">
              <Sparkles />
              插入示例
            </button>
            <small>{{ tab.text.length }} / 2000</small>
          </div>
        </div>
      </div>
      <div class="spec">
        <div class="row">
          <span>
            <Box />
            生成模型
          </span>
          本地插画模型
        </div>
        <div class="row">
          <span>
            <Image />
            输出规格
          </span>
          768 × 768 PNG · 1 张
        </div>
      </div>
      <small class="hint">演示模式 · 用于体验生成流程，按描述摘要绘制几何风景。</small>
      <div class="submit">
        <p v-if="sim.unavailable" class="danger">当前模型暂不可用，请稍后重试</p>
        <p v-else-if="me && sim.loading">正在查询余额…</p>
        <p v-else-if="short" class="danger">本次需要 {{ price }} 点，还差 {{ price - me.balance }} 点</p>
        <p v-else>本次冻结 {{ price }} 点，成功后扣除</p>
        <button
          class="primary wide"
          :disabled="
            !tab.text.trim() ||
            busy ||
            !!(me && sim.loading) ||
            current?.status === '核对中' ||
            (current?.status === '已完成' && sim.broken)
          "
          @click="generate"
        >
          <Zap v-if="short" />
          <Sparkles v-else />
          {{
            !me
              ? '登录查看报价'
              : busy
                ? '已提交'
                : current?.status === '核对中'
                  ? '正在核对结果'
                  : short
                    ? '补充算力'
                    : '生成图片 · ' + price + ' 点'
          }}
        </button>
      </div>
    </div>
    <div class="card preview" ref="preview">
      <div class="row">
        <h2>本次创作</h2>
        <button class="link" v-if="current" @click="tab.selected = ''">
          <Plus />
          新建创作
        </button>
        <small v-else>
          <Maximize2 />
          1 : 1
        </small>
      </div>
      <div class="stage">
        <div
          v-if="!current"
          class="sample"
          :class="{ product: tab.app }"
          role="img"
          :aria-label="app.example"
        >
          <span>示例图</span>
        </div>
        <img
          v-else-if="current.status === '已完成' && !sim.broken"
          :src="png(current.seed)"
          alt="本次生成的作品"
        />
        <TaskState v-else :task="current" />
      </div>
      <div v-if="current?.status === '已完成' && !sim.broken" class="row preview-actions">
        <small>作品已保存 · {{ current.token ? '已公开' : '仅自己可见' }}</small>
        <div class="inline">
          <RouterLink class="secondary" :to="'/works/' + current.id">
            <Share2 />
            管理分享
          </RouterLink>
          <a class="primary" :href="png(current.seed)" download="LingCanvas.png">
            <Download />
            下载 PNG
          </a>
        </div>
      </div>
      <small v-else-if="!current" class="center">示例仅供参考，实际输出为本地演示图</small>
    </div>
  </section>
  <section class="card recent">
    <div class="row">
      <h2>
        <History />
        最近任务
      </h2>
      <RouterLink class="link muted" to="/library">
        查看更多
        <ArrowRight />
      </RouterLink>
    </div>
    <div class="rail" v-if="me?.tasks.length">
      <button
        v-for="t in me.tasks.slice(0, 10)"
        :key="t.id"
        :class="{ chosen: t.id === tab.selected }"
        @click="
          () => {
            tab.selected = t.id;
            preview.scrollIntoView({ block: 'nearest' });
          }
        "
      >
        <img v-if="t.status === '已完成' && !sim.broken" :src="png(t.seed)" alt="查看作品" />
        <span v-else>{{ t.status }}</span>
      </button>
    </div>
    <p v-else>开始创作后，你的任务会出现在这里。</p>
  </section>
  <Modal v-if="modal" :title="modal" @close="modal = ''">
    <template v-if="needsQuote && modal === '价格已更新'">
      <p>原价 {{ price === 15 ? 10 : 15 }} 点　最新报价 {{ price }} 点</p>
      <button
        class="primary"
        @click="
          () => {
            needsQuote = false;
            modal = '';
          }
        "
      >
        确认新报价，返回创作
      </button>
    </template>
    <template v-else>
      <p>{{ app.example }}</p>
      <button class="primary" @click="example">替换描述</button>
    </template>
  </Modal>
</template>
