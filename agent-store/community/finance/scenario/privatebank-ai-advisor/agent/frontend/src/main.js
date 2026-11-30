import { createApp } from 'vue'
import { createPinia } from 'pinia'
import App from './App.vue'
import { router } from './router'
// FEAT-20261023-24：全局设计 Token（CR-PBA-UI-20261023-01 §4.1，REQ-0031@r2）
import './styles/tokens.css'

createApp(App).use(createPinia()).use(router).mount('#app')
