import axios from 'axios'

// 超时统一放宽：embedding 接口单条可达 40s+、整批 60 条可达 80s+，
// 且慢请求会触发一次重试；再叠加 LLM 生成，60s 级超时必然误杀
const api = axios.create({ baseURL: '/api', timeout: 300000 })

export function fetchUsers() { return api.get('/users').then(r => r.data) }
export function postCreateUser(data) { return api.post('/users', data).then(r => r.data) }
export function deleteUser(customerId) { return api.delete(`/users/${customerId}`).then(r => r.data) }
export function fetchCurrentUser(customerId) { return api.get('/user/current', { params: { customer_id: customerId } }).then(r => r.data) }
export function postRecommend(customerId, instruction = '') { return api.post('/recommend', { customer_id: customerId, instruction }).then(r => r.data) }
export function fetchSessionContext(customerId) { return api.get('/session/context', { params: { customer_id: customerId } }).then(r => r.data) }
export function fetchMetrics() { return api.get('/metrics').then(r => r.data) }
export function fetchReport(customerId, instruction = '') { return api.post('/report/asset-allocation', { customer_id: customerId, instruction }, { timeout: 300000 }).then(r => r.data) }
export function fetchProducts() { return api.get('/products').then(r => r.data) }
export function postCreateProduct(data) { return api.post('/products', data, { timeout: 300000 }).then(r => r.data) }
export function deleteProduct(productId) { return api.delete(`/products/${productId}`).then(r => r.data) }
export function fetchOneProduct(productId) { return api.get('/products').then(r => r.data.find(p => p.product_id === productId)) }
export function fetchOneRecDemo() { return api.get('/onerec/demo', { timeout: 300000 }).then(r => r.data) }
export function postOneRecRecommend(instruction = '', customerId = '', topK = 4) {
  return api.post('/onerec/recommend', { instruction, customer_id: customerId, top_k: topK }, { timeout: 300000 }).then(r => r.data)
}
export function postOneRecVsLlm(instruction = '', customerId = '', topK = 4) {
  return api.post('/onerec/vs_llm', { instruction, customer_id: customerId, top_k: topK }, { timeout: 300000 }).then(r => r.data)
}
export function postRebuildSids() {
  return api.post('/onerec/rebuild_sids', {}, { timeout: 300000 }).then(r => r.data)
}
