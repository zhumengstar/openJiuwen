import { createRouter, createWebHistory } from 'vue-router'

const routes = [
  { path: '/', component: () => import('../views/Workbench.vue') },
  { path: '/report/:customerId', component: () => import('../views/ReportView.vue') },
  { path: '/monitor', component: () => import('../views/MonitorView.vue') },
  { path: '/products', component: () => import('../views/ProductCatalog.vue') },
  { path: '/onerec', component: () => import('../views/OneRecDemo.vue') },
]

export default createRouter({ history: createWebHistory(), routes })
