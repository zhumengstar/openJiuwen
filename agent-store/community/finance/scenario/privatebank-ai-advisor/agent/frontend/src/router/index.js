import { createRouter, createWebHistory } from 'vue-router'
import { useAuthStore } from '../stores/auth'

// FEAT-05 F4：六页面 + 登录；守卫只做 UX，权限以后端为准
export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', name: 'login', component: () => import('../views/LoginView.vue'), meta: { public: true } },
    {
      path: '/',
      component: () => import('../views/ShellView.vue'),
      children: [
        { path: '', redirect: '/overview' },
        { path: 'overview', name: 'overview', component: () => import('../views/OverviewView.vue'), meta: { nav: '总览' } },
        { path: 'allocation', name: 'allocation', component: () => import('../views/AllocationView.vue'), meta: { nav: '战略配置' } },
        { path: 'alternatives', name: 'alternatives', component: () => import('../views/AlternativesView.vue'), meta: { nav: '另类估值' } },
        { path: 'liquidity', name: 'liquidity', component: () => import('../views/LiquidityView.vue'), meta: { nav: '流动性' } },
        { path: 'reviews', name: 'reviews', component: () => import('../views/ReviewView.vue'), meta: { nav: '业务复核' } },
        { path: 'agents', name: 'agents', component: () => import('../views/AgentsView.vue'), meta: { nav: '智能体' } },
        { path: 'evaluation', name: 'evaluation', component: () => import('../views/EvaluationView.vue'), meta: { nav: '评测治理' } },
        { path: 'reports', name: 'reports', component: () => import('../views/ReportsView.vue'), meta: { nav: '报告与发布' } },
      ],
    },
    { path: '/:pathMatch(.*)*', redirect: '/overview' },
  ],
})

router.beforeEach((to) => {
  const auth = useAuthStore()
  if (to.meta.public) return true
  if (!auth.token) return { name: 'login', query: { redirect: to.fullPath } }
  return true
})
