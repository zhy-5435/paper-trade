import { createRouter, createWebHistory } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { homePathForRole } from '@/utils/constants'

const router = createRouter({
  history: createWebHistory(),
  scrollBehavior: () => ({ top: 0 }),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/LoginView.vue'),
      meta: { public: true, title: '登录' },
    },
    {
      path: '/',
      component: () => import('@/layouts/MainLayout.vue'),
      redirect: '/trade',
      children: [
        {
          path: 'trade',
          name: 'trade',
          component: () => import('@/views/TradeView.vue'),
          meta: { title: '交易工作台', roles: [1] },
        },
        {
          path: 'assets',
          name: 'assets',
          component: () => import('@/views/AssetView.vue'),
          meta: { title: '资产中心', roles: [1] },
        },
        {
          path: 'orders',
          name: 'orders',
          component: () => import('@/views/OrderView.vue'),
          meta: { title: '订单与成交', roles: [1] },
        },
        {
          path: 'admin/stocks',
          name: 'admin-stocks',
          component: () => import('@/views/admin/StockAdminView.vue'),
          meta: { title: '股票管理', roles: [2] },
        },
        {
          path: 'admin/settlement',
          name: 'admin-settlement',
          component: () => import('@/views/admin/SettlementView.vue'),
          meta: { title: '日切清算', roles: [2] },
        },
      ],
    },
    {
      path: '/:pathMatch(.*)*',
      redirect: '/',
    },
  ],
})

router.beforeEach((to) => {
  const auth = useAuthStore()
  if (to.meta.public) {
    return auth.isLoggedIn ? homePathForRole(auth.role) : true
  }
  if (!auth.isLoggedIn) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  if (to.meta.roles && !to.meta.roles.includes(auth.role)) {
    return homePathForRole(auth.role)
  }
  return true
})

router.afterEach((to) => {
  document.title = `${to.meta.title ?? 'StockSim'} · StockSim`
})

export default router