<script setup>
import { Brush, Camera, ArrowRight, ArrowUpRight, Quote, Zap } from 'lucide-vue-next';
import { tools } from './model';
import { tab, sim, db, now } from './store';
</script>
<template>
  <section class="intro">
    <h1>
      让
      <span>灵感</span>
      变成画面
      <svg viewBox="0 0 48 46" aria-hidden="true">
        <path d="M8 21Q18 19 21 5Q23 18 34 21Q23 24 21 37Q18 24 8 21" fill="#7964f6" />
        <path
          d="M30 9Q36 8 37 1Q39 8 45 9Q39 11 37 17Q36 11 30 9M1 35Q7 34 8 28Q10 34 15 35Q10 37 8 42Q7 37 1 35"
          fill="#b09aff"
        />
      </svg>
    </h1>
    <p>选择一个创作工具，用文字描述你想看到的画面</p>
  </section>
  <section class="tools">
    <article v-for="(tool, i) in tools" :key="tool.title" class="card tool">
      <div class="sample" :class="{ product: i }" role="img" :aria-label="tool.example">
        <span>示例图</span>
      </div>
      <div class="info stack">
        <div class="row">
          <h2>
            <i>
              <Camera v-if="i" />
              <Brush v-else />
            </i>
            {{ tool.title }}
          </h2>
          <small class="cost">
            <Zap />
            {{ sim.price ? 15 : 10 }} 点 / 张
          </small>
        </div>
        <p>{{ tool.desc }}</p>
        <div class="quote">
          <Quote fill="currentColor" />
          {{ tool.example }}
        </div>
        <RouterLink
          class="primary"
          to="/create"
          @click="
            () => {
              tab.app = i;
              tab.selected = '';
            }
          "
        >
          用这个工具
          <ArrowRight />
        </RouterLink>
      </div>
    </article>
  </section>
  <RouterLink v-if="!sim.hideSale && now < db.start + 7200000" class="promo row" to="/credits?tab=sale">
    <div class="inline">
      <div class="coin"><Zap fill="white" /></div>
      <div>
        <strong>限时算力特惠</strong>
        <span>
          100 点算力仅需
          <b>¥4.90</b>
        </span>
      </div>
    </div>
    <span class="link">
      查看活动
      <ArrowUpRight />
    </span>
  </RouterLink>
</template>
