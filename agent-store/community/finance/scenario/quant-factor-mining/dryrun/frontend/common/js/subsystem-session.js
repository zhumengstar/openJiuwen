/** dryrun 子系统会话：须由 setAdvisorSubsystemOk 显式写入，不自动放行 */
(function () {
    'use strict';
    var KEY = 'fm_dryrun_session';
    window.isAdvisorSubsystemOk = function (subsysId) {
        try {
            if (localStorage.getItem(KEY) === '1') return true;
            if (subsysId) return localStorage.getItem('advisor_subsys_' + subsysId) === '1';
            return false;
        } catch (e) {
            return false;
        }
    };
    window.setAdvisorSubsystemOk = function (subsysId) {
        try {
            localStorage.setItem(KEY, '1');
            if (subsysId) localStorage.setItem('advisor_subsys_' + subsysId, '1');
        } catch (e) {}
    };
})();
