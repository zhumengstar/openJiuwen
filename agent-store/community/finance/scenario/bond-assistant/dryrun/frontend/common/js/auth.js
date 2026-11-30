/**
 * 债券报价助手 — 登录态（Flask Session Cookie）
 */
(function(global) {
    'use strict';

    function apiBase() {
        // 与后台同域同端口（Flask 托管 frontend 或 Nginx 反代）时走同源 /api
        if (global.location && global.location.protocol && global.location.protocol.indexOf('http') === 0) {
            return global.location.origin + '/api';
        }
        // 非 http 预览时用相对路径，避免硬编码内网回环地址
        return '/api';
    }

    function loginPath() {
        var p = global.location.pathname || '';
        if (p.indexOf('/frontend/') >= 0) return './login.html';
        return 'login.html';
    }

    function homePath() {
        var p = global.location.pathname || '';
        if (p.indexOf('/frontend/') >= 0) return './index.html';
        return 'index.html';
    }

    function redirectLogin() {
        var path = global.location.pathname || '';
        if (path.indexOf('login.html') >= 0) return;
        global.location.replace(loginPath());
    }

    function redirectHome() {
        global.location.replace(homePath());
    }

    function fetchSession() {
        return fetch(apiBase() + '/auth/session', { credentials: 'same-origin' })
            .then(function(r) { return r.json(); });
    }

    /** 受保护页面：未登录则跳转登录页，已登录执行 onReady */
    function requireAuthPage(onReady) {
        fetchSession()
            .then(function(res) {
                if (res.code === 200 && res.data && res.data.logged_in) {
                    if (typeof onReady === 'function') onReady(res.data);
                    return;
                }
                redirectLogin();
            })
            .catch(function() { redirectLogin(); });
    }

    /** 登录页：已登录时不自动跳转，便于选择 dryrun / agent 模式 */
    function redirectIfLoggedIn() {
        /* no-op: 双入口由用户选择 */
    }

    function login(username, password) {
        return fetch(apiBase() + '/auth/login', {
            method: 'POST',
            credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ username: username, password: password }),
        }).then(function(r) {
            return r.json().then(function(body) {
                return { ok: r.ok && body.code === 200, status: r.status, body: body };
            });
        });
    }

    function logout() {
        return fetch(apiBase() + '/auth/logout', {
            method: 'POST',
            credentials: 'same-origin',
        }).then(function() { redirectLogin(); }).catch(redirectLogin);
    }

    global.BondAuth = {
        apiBase: apiBase,
        requireAuthPage: requireAuthPage,
        redirectIfLoggedIn: redirectIfLoggedIn,
        redirectLogin: redirectLogin,
        login: login,
        logout: logout,
    };
})(window);
