/** dryrun：不旁路门户鉴权；登录态由业务 session 判定 */
(function () {
    'use strict';
    window.isLoggedIn = function () {
        if (window.BondAuth && typeof window.BondAuth.fetchSession === 'function') {
            return false; // 同步路径未知时保守为未登录；页面应走 session 校验
        }
        try {
            return sessionStorage.getItem('bond_session_ok') === '1';
        } catch (e) {
            return false;
        }
    };
    window.getSessionUser = function () {
        try {
            return sessionStorage.getItem('bond_session_user') || '';
        } catch (e2) {
            return '';
        }
    };
})();
