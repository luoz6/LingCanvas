import { createApp } from 'vue'
import { createRouter, createWebHistory } from 'vue-router'
import App from './App.vue'
import Plaza from './Plaza.vue'
import Studio from './Studio.vue'
import Credits from './Credits.vue'
import Purchase from './Purchase.vue'
import Collection from './Collection.vue'
import Work from './Work.vue'
import './style.css'

const routes = [
  ['/', Plaza, '应用广场'],
  ['/create', Studio, '创作'],
  ['/credits', Credits, '算力中心'],
  ['/purchases/:id', Purchase, '购买进度'],
  ['/library', Collection, '任务与作品'],
  ['/works/:id', Work, '作品详情'],
  ['/s/:token', Work, '作品分享'],
  ['/favorites', Collection, '我的收藏'],
].map(([path, component, name]) => ({ path, component, name }))
routes.push({ path: '/:pathMatch(.*)*', redirect: '/' })
const router = createRouter({ history: createWebHistory(), routes, scrollBehavior: () => ({ top: 0 }) })
router.afterEach((to) => (document.title = String(to.name) + ' · 灵绘 LingCanvas'))
createApp(App).use(router).mount('#app')
