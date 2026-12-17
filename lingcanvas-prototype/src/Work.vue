<script setup>
import { computed, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { Lock, Globe, Heart, Download, Link, ExternalLink, ImageOff } from 'lucide-vue-next';
import { me, works, sim, tab, online, tick, say, requireUser } from './store';
import { id, date } from './model';
import { png } from './render';
import Modal from './Modal.vue';
const route = useRoute();
const shared = computed(() => !!route.params.token);
const work = computed(() =>
  shared.value
    ? works.value.find((t) => t.token === route.params.token)
    : me.value?.tasks.find((t) => t.id === route.params.id && t.status === '已完成'),
);
const saved = computed(() => me.value?.favorites.some((f) => f.id === work.value?.id));
const path = computed(() => '/s/' + work.value?.token);
const url = computed(() => location.origin + path.value);
const dialog = ref(''),
  failure = ref('');
let version;
function confirm(action) {
  version = work.value.version;
  dialog.value = action;
}
watch(
  () => tab.phone,
  () => {
    dialog.value = '';
    failure.value = '';
  },
);
function update(action) {
  dialog.value = '';
  if (!online()) return;
  tick();
  const t = work.value;
  if (!t) return;
  if (action === '刷新状态') return say(t.review === '审核中' ? '仍在审核中，请稍后再查' : t.review);
  if (sim.conflict || version !== t.version) {
    sim.conflict = false;
    return (failure.value = '作品状态已更新，请确认最新状态');
  }
  failure.value = '';
  if (action === '提交审核') {
    t.review = '审核中';
    t.reviewAt = Date.now() + 4500;
    t.decision = sim.reject ? '未通过' : '已通过';
  } else if (action === '撤回分享') {
    t.token = '';
    t.withdrawn = true;
    say('已撤回分享，原链接已失效');
  } else if (t.review === '已通过' && !t.token) {
    t.token = id();
    say('作品已公开');
  }
  t.version++;
}
function save() {
  if (!requireUser('登录后回到当前作品，点击收藏即可保存') || !online() || saved.value || !work.value)
    return;
  me.value.favorites.unshift({ id: work.value.id, time: Date.now() });
  say('已收藏到「我的收藏」');
}
async function copy() {
  try {
    await navigator.clipboard.writeText(url.value);
    say('已复制分享链接');
  } catch {
    dialog.value = '手动复制链接';
  }
}
</script>
<template>
  <div v-if="!work" class="empty card">
    <ImageOff />
    <h2>作品已不可用</h2>
    <button v-if="!shared && !me" class="primary" @click="requireUser('登录作者账号查看作品')">
      登录
    </button>
    <RouterLink class="link" to="/">回到应用广场</RouterLink>
  </div>
  <section v-else :class="shared ? 'shared stack' : 'detail'">
    <div v-if="sim.broken" class="empty card">
      <ImageOff />
      图片暂时加载失败
      <button class="secondary" @click="online() && (sim.broken = false)">重新加载图片</button>
    </div>
    <img v-else class="art" :src="png(work.seed)" alt="灵绘作品" />
    <template v-if="shared">
      <RouterLink v-if="saved" to="/favorites" class="secondary">
        <Heart fill="currentColor" />
        已收藏 · 查看收藏
      </RouterLink>
      <button v-else class="primary" @click="save">
        <Heart />
        收藏到我的收藏
      </button>
    </template>
    <aside v-else class="card stack">
      <RouterLink class="link muted" to="/library">← 任务与作品</RouterLink>
      <h1>作品详情</h1>
      <p>{{ date(work.time) }} · {{ work.points }} 点</p>
      <small>768 × 768 PNG · 演示模式</small>
      <a v-if="!sim.broken" class="primary" :href="png(work.seed)" download="LingCanvas.png">
        <Download />
        下载 PNG
      </a>
      <hr />
      <h2>
        <Globe v-if="work.token" />
        <Lock v-else />
        {{ work.token ? '已公开' : '私有 · ' + work.review }}
      </h2>
      <p v-if="failure" role="alert" class="danger">{{ failure }}</p>
      <template v-if="work.token">
        <RouterLink class="link" target="_blank" rel="noopener" :to="path">
          打开分享页
          <ExternalLink />
        </RouterLink>
        <button class="secondary" @click="copy">
          <Link />
          复制分享链接
        </button>
        <button class="link danger" @click="confirm('撤回分享')">撤回分享</button>
      </template>
      <template v-else-if="work.review === '未提交'">
        <p>仅自己可见。审核通过后，仍由你决定是否发布。</p>
        <button
          class="secondary"
          @click="
            () => {
              confirm('提交审核');
              update('提交审核');
            }
          "
        >
          提交审核
        </button>
      </template>
      <template v-else-if="work.review === '审核中'">
        <p>正在等待审核，作品仍为私有。</p>
        <button class="secondary" @click="update('刷新状态')">刷新状态</button>
      </template>
      <p v-else-if="work.review === '未通过'">当前版本不支持再次提交，你仍可下载原图。</p>
      <template v-else>
        <p>
          {{
            work.withdrawn
              ? '原链接已失效，再次发布会生成新链接。'
              : '发布后，持有链接的人可以查看这张图。'
          }}
        </p>
        <button class="secondary" @click="confirm('发布作品')">
          {{ work.withdrawn ? '重新发布' : '发布作品' }}
        </button>
      </template>
    </aside>
    <Modal v-if="dialog" :title="dialog" @close="dialog = ''">
      <input v-if="dialog === '手动复制链接'" :value="url" readonly @focus="$event.target.select()" />
      <template v-else>
        <p>
          {{
            dialog === '撤回分享'
              ? '原链接将立即失效，已保存的副本无法收回。'
              : '所有持有链接的人都能查看作品，确认公开？'
          }}
        </p>
        <button class="primary" @click="update(dialog)">
          确认{{ dialog === '撤回分享' ? '撤回' : '发布' }}
        </button>
      </template>
    </Modal>
  </section>
</template>
