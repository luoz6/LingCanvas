<script setup>
import { computed, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { Images, Heart, ImageOff } from 'lucide-vue-next';
import { tab, me, works, sim, say, online, requireUser } from './store';
import { date } from './model';
import { png } from './render';
import Modal from './Modal.vue';
import TaskState from './TaskState.vue';
const route = useRoute();
const fav = route.name === '我的收藏';
const finished = ref(false),
  limit = ref(12),
  remove = ref('');
const items = computed(() => {
  if (!me.value) return [];
  if (fav)
    return me.value.favorites
      .map((f) => {
        const t = works.value.find((t) => t.id === f.id && t.token);
        return t && { ...t, saved: f.time };
      })
      .filter(Boolean);
  return me.value.tasks.slice(0, 50).filter((t) => !finished.value || t.status === '已完成');
});
watch(
  () => tab.phone,
  () => {
    limit.value = 12;
    remove.value = '';
    finished.value = false;
  },
);
function unstar() {
  if (!online()) {
    remove.value = '';
    return;
  }
  me.value.favorites = me.value.favorites.filter((f) => f.id !== remove.value);
  remove.value = '';
  say('已从收藏中移除');
}
</script>
<template>
  <h1>{{ route.name }}</h1>
  <div v-if="!fav" class="tabs">
    <button :class="{ active: !finished }" @click="finished = false">最近任务</button>
    <button :class="{ active: finished }" @click="finished = true">已出图</button>
    <small>最近 50 个任务</small>
  </div>
  <section v-if="!items.length" class="empty card">
    <Heart v-if="fav" />
    <Images v-else />
    <p>
      {{
        !me
          ? '登录后查看' + route.name
          : fav
            ? '打开朋友分享的作品，点收藏就能在这里找到它'
            : finished
              ? '最近还没有完成的作品'
              : '还没有创作任务'
      }}
    </p>
    <button v-if="!me" class="primary" @click="requireUser('登录后查看' + route.name)">登录</button>
    <RouterLink v-else class="primary" to="/create">去创作</RouterLink>
  </section>
  <section v-else class="grid" :class="{ tasks: !fav && !finished }">
    <article class="card tile" v-for="t in items.slice(0, limit)" :key="t.id">
      <template v-if="t.status === '已完成'">
        <div v-if="sim.broken" class="empty">
          <ImageOff />
          <button class="link" @click="online() && (sim.broken = false)">重新加载图片</button>
        </div>
        <RouterLink v-else :to="fav ? '/s/' + t.token : '/works/' + t.id">
          <img loading="lazy" :src="png(t.seed)" alt="打开作品" />
        </RouterLink>
      </template>
      <TaskState v-else :task="t" />
      <div class="caption">
        <div class="row">
          <small>{{ date(t.saved || t.time) }}{{ fav ? ' 收藏' : ' · ' + t.points + ' 点' }}</small>
          <button v-if="fav" class="icon" aria-label="取消收藏" @click="remove = t.id">
            <Heart fill="currentColor" />
          </button>
          <RouterLink
            v-else
            class="link"
            :to="t.status === '已完成' ? '/works/' + t.id : '/create'"
            @click="tab.selected = t.id"
          >
            {{ t.status === '已完成' ? '作品详情' : '查看任务' }}
          </RouterLink>
        </div>
        <small v-if="!fav">任务号 {{ t.id }}</small>
      </div>
    </article>
  </section>
  <button class="secondary more" v-if="items.length > limit" @click="limit += 12">加载更多</button>
  <Modal v-if="remove" title="取消收藏？" @close="remove = ''">
    <p>仅从你的收藏中移除，不影响原作品。</p>
    <button class="primary" @click="unstar">确认移除</button>
  </Modal>
</template>
