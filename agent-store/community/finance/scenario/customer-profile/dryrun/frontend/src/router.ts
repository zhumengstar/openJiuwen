import { createRouter, createWebHistory } from 'vue-router'
import { getToken } from './api/client'

// 登录/主框架两态（对齐原版单页 + Tab 结构；保留 /cp/ base 支持刷新与深链）
export const router = createRouter({
  history: createWebHistory('/cp/'),
  routes: [
    { path: '/', name: 'home', component: () => import('./views/HomeView.vue') },
    { path: '/login', name: 'login', component: () => import('./views/LoginView.vue') },
    { path: '/:pathMatch(.*)*', redirect: '/' }
  ]
})

router.beforeEach((to) => {
  if (to.name !== 'login' && !getToken()) return { name: 'login' }
  if (to.name === 'login' && getToken()) return { name: 'home' }
  return true
})
