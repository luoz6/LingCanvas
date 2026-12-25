import { createRouter, createWebHistory } from 'vue-router'
import { installShellViewTransitions } from '@/utils/viewTransition'

export const router = createRouter({
  history: createWebHistory(),
  scrollBehavior(to, from) {
    if (to.hash === '#pending-purchases') return { el: to.hash }
    if (to.name === 'credits' && from.name === 'credits' && to.query.tab) return false
    if (to.hash) return { el: to.hash, behavior: 'smooth' }
    return { top: 0 }
  },
  routes: [
    {
      path: '/',
      name: 'welcome',
      component: () => import('@/views/WelcomeView.vue'),
      meta: { title: '欢迎', screenId: '00', hideShell: true, theme: 'light' }
    },
    {
      path: '/welcome',
      redirect: '/'
    },
    {
      path: '/plaza',
      name: 'plaza',
      component: () => import('@/views/PlazaView.vue'),
      meta: { title: '发现广场', screenId: '01', theme: 'light' }
    },
    {
      path: '/explore',
      name: 'explore',
      component: () => import('@/views/ExploreView.vue'),
      meta: { title: '灵感社区', theme: 'light' }
    },
    {
      path: '/explore/:postId',
      name: 'explore-post',
      component: () => import('@/views/ExplorePostView.vue'),
      meta: { title: '社区作品', theme: 'light' }
    },
    {
      path: '/templates',
      name: 'templates',
      component: () => import('@/views/TemplatesView.vue'),
      meta: { title: '多风格模板', theme: 'light' }
    },
    {
      path: '/create',
      name: 'create',
      component: () => import('@/views/CreationEntry.vue'),
      meta: { title: '创作画布', screenId: '02', studioRail: true, theme: 'light' }
    },
    {
      path: '/batches/:batchId',
      name: 'batch-detail',
      component: () => import('@/views/BatchDetailView.vue'),
      meta: { title: '批次比稿', screenId: '03', studioRail: true, theme: 'light' }
    },
    {
      path: '/credits',
      name: 'credits',
      component: () => import('@/views/CreditsView.vue'),
      meta: { title: '算力中心', screenId: '04', theme: 'light' }
    },
    {
      path: '/ops',
      name: 'ops-overview',
      component: () => import('@/views/OpsOverviewView.vue'),
      meta: { title: '运营看板', theme: 'light' }
    },
    {
      path: '/ops/reviews',
      name: 'ops-reviews',
      component: () => import('@/views/OpsReviewsView.vue'),
      meta: { title: '内容审核', theme: 'light' }
    },
    {
      path: '/ops/tasks',
      name: 'ops-tasks',
      component: () => import('@/views/OpsDiagnosticsView.vue'),
      props: { section: 'tasks' },
      meta: { title: '任务排查', theme: 'light' }
    },
    {
      path: '/ops/channels',
      name: 'ops-channels',
      component: () => import('@/views/OpsChannelsView.vue'),
      meta: { title: '渠道管理', theme: 'light' }
    },
    {
      path: '/ops/audit',
      name: 'ops-audit',
      component: () => import('@/views/OpsDiagnosticsView.vue'),
      props: { section: 'audit' },
      meta: { title: '操作审计', theme: 'light' }
    },
    {
      path: '/ops/reconciliation',
      name: 'ops-reconciliation',
      component: () => import('@/views/OpsReconciliationView.vue'),
      meta: { title: '运营对账', theme: 'light' }
    },
    {
      path: '/credits/orders',
      name: 'purchase-history',
      component: () => import('@/views/PurchaseHistoryView.vue'),
      meta: { title: '购买记录', theme: 'light' }
    },
    {
      path: '/purchases/:requestId',
      name: 'purchase-progress',
      component: () => import('@/views/PurchaseProgressView.vue'),
      meta: { title: '购买进度', screenId: '05', theme: 'light' }
    },
    {
      path: '/messages',
      name: 'inbox',
      component: () => import('@/views/InboxView.vue'),
      meta: { title: '消息中心', theme: 'light' }
    },
    {
      path: '/library',
      name: 'library',
      component: () => import('@/views/LibraryView.vue'),
      meta: { title: '任务中心', screenId: '06', theme: 'light' }
    },
    {
      path: '/works/:assetId',
      name: 'work-detail',
      component: () => import('@/views/WorkDetailView.vue'),
      meta: { title: '作品详情', screenId: '07', theme: 'light' }
    },
    {
      path: '/s/:token',
      name: 'public-share',
      component: () => import('@/views/PublicShareView.vue'),
      meta: { title: '作品分享', screenId: '08', simplifiedHeader: true, theme: 'light' }
    },
    {
      path: '/favorites',
      name: 'favorites',
      redirect: { path: '/space', query: { tab: 'favorites' } }
    },
    {
      path: '/space',
      name: 'space',
      component: () => import('@/views/SpaceView.vue'),
      meta: { title: '个人空间', screenId: '09', theme: 'light' }
    },
    {
      path: '/:pathMatch(.*)*',
      name: 'not-found',
      component: () => import('@/views/NotFoundView.vue'),
      meta: { title: '页面未找到', theme: 'light' }
    }
  ]
})

router.afterEach((to) => {
  const label = (to.meta?.title as string) || '灵绘'
  document.title = to.name === 'welcome' ? '灵绘 LingCanvas · AI 视觉创作平台' : `${label} · 灵绘 LingCanvas`
})

installShellViewTransitions(router)
