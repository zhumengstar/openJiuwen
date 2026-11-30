/**
 * CSRF Token 管理模块
 * 自动获取 CSRF token 并为所有 fetch 请求添加 X-CSRFToken 头
 */

let _csrfToken = null;

/**
 * 获取 CSRF Token（带缓存）
 */
async function getCsrfToken() {
    if (_csrfToken) {
        return _csrfToken;
    }
    try {
        const resp = await fetch('/api/csrf_token');
        const data = await resp.json();
        _csrfToken = data.csrf_token;
        return _csrfToken;
    } catch (e) {
        console.error('Failed to get CSRF token:', e);
        return null;
    }
}

/**
 * 包装原生 fetch，自动添加 CSRF Token
 */
const _originalFetch = window.fetch;
window.fetch = async function(url, options = {}) {
    // 仅对同源请求添加 CSRF Token
    const isSameOrigin = url.startsWith('/') || url.startsWith(window.location.origin);
    const isModifyingMethod = ['POST', 'PUT', 'DELETE', 'PATCH'].includes(
        (options.method || 'GET').toUpperCase()
    );

    if (isSameOrigin && isModifyingMethod) {
        const token = await getCsrfToken();
        if (token) {
            options.headers = options.headers || {};
            if (options.headers instanceof Headers) {
                options.headers.set('X-CSRFToken', token);
            } else if (typeof options.headers === 'object') {
                options.headers['X-CSRFToken'] = token;
            }
        }
    }

    return _originalFetch.call(this, url, options);
};

// 页面加载完成后预取 CSRF Token
document.addEventListener('DOMContentLoaded', function() {
    getCsrfToken();
});
