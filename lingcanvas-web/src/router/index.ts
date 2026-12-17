import { createRouter, createWebHistory } from 'vue-router'

export const router = createRouter({
  history: createWebHistory(),
  scrollBehavior(to, from) {
    if (to.hash === '#pending-purchases') return { el: to.hash }
    if (to.meta.demo && to.path === from.path) return false
    return { top: 0 }
  },
  routes: [
    {
      path: '/',
      name: 'plaza',
      component: () => import('@/views/PlazaView.vue'),
      meta: { title: '应用广场', screenId: '01' }
    },
    ...['/demo', '/demo/traces/:caseId', '/demo/scheduling', '/demo/reports/:reportId'].map(path => ({
      path,
      component: () => import('@/views/DemoView.vue'),
      meta: { title: '技术演示', demo: true }
    })),
    {
      path: '/explore',
      name: 'explore',
      component: () => import('@/views/ExploreView.vue'),
      meta: { title: '灵感社区' }
    },
    {
      path: '/explore/:postId',
      name: 'explore-post',
      component: () => import('@/views/ExplorePostView.vue'),
      meta: { title: '社区作品' }
    },
    {
      path: '/templates',
      name: 'templates',
      component: () => import('@/views/TemplatesView.vue'),
      meta: { title: '创作模板' }
    },
    {
      path: '/create',
      name: 'create',
      component: () => import('@/views/CreationEntry.vue'),
      meta: { title: '创作工作台', screenId: '03' }
    },
    {
      path: '/batches/:batchId',
      name: 'batch-detail',
      component: () => import('@/views/BatchDetailView.vue'),
      meta: { title: '批次进度' }
    },
    {
      path: '/credits',
      name: 'credits',
      component: () => import('@/views/CreditsView.vue'),
      meta: { title: '算力中心', screenId: '04' }
    },
    {
      path: '/ops',
      name: 'ops-overview',
      component: () => import('@/views/OpsOverviewView.vue'),
      meta: { title: '运营看板' }
    },
    {
      path: '/ops/reviews',
      name: 'ops-reviews',
      component: () => import('@/views/OpsReviewsView.vue'),
      meta: { title: '内容审核' }
    },
    {
      path: '/ops/tasks',
      name: 'ops-tasks',
      component: () => import('@/views/OpsDiagnosticsView.vue'),
      props: { section: 'tasks' },
      meta: { title: '任务排查' }
    },
    {
      path: '/ops/channels',
      name: 'ops-channels',
      component: () => import('@/views/OpsChannelsView.vue'),
      meta: { title: '渠道管理' }
    },
    {
      path: '/ops/audit',
      name: 'ops-audit',
      component: () => import('@/views/OpsDiagnosticsView.vue'),
      props: { section: 'audit' },
      meta: { title: '操作审计' }
    },
    {
      path: '/ops/reconciliation',
      name: 'ops-reconciliation',
      component: () => import('@/views/OpsReconciliationView.vue'),
      meta: { title: '运营对账' }
    },
    {
      path: '/credits/orders',
      name: 'purchase-history',
      component: () => import('@/views/PurchaseHistoryView.vue'),
      meta: { title: '购买记录' }
    },
    {
      path: '/purchases/:requestId',
      name: 'purchase-progress',
      component: () => import('@/views/PurchaseProgressView.vue'),
      meta: { title: '购买进度', screenId: '05' }
    },
    {
      path: '/messages',
      name: 'inbox',
      component: () => import('@/views/InboxView.vue'),
      meta: { title: '消息' }
    },
    {
      path: '/library',
      name: 'library',
      component: () => import('@/views/LibraryView.vue'),
      meta: { title: '任务与作品', screenId: '06' }
    },
    {
      path: '/works/:assetId',
      name: 'work-detail',
      component: () => import('@/views/WorkDetailView.vue'),
      meta: { title: '作品详情', screenId: '07' }
    },
    {
      path: '/s/:token',
      name: 'public-share',
      component: () => import('@/views/PublicShareView.vue'),
      meta: { title: '作品分享', screenId: '08', simplifiedHeader: true }
    },
    {
      path: '/favorites',
      name: 'favorites',
      component: () => import('@/views/FavoritesView.vue'),
      meta: { title: '我的收藏', screenId: '09' }
    },
    {
      path: '/:pathMatch(.*)*',
      redirect: '/'
    }
  ]
})

router.afterEach((to) => {
  const label = (to.meta?.title as string) || '灵绘'
  document.title = `${label} · 灵绘 LingCanvas`
})
