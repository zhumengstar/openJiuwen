"""测试执行入口。

用法:
  python run.py              交互式选环境+勾选用例
  python run.py all          全部用例（默认环境）
  python run.py 1            admin全量（TC-00~TC-03+自动清理）
  python run.py 2            用户侧全量（TC-00+TC-04+TC-05+自动清理）
  python run.py lite         精简版（TC-00+TC-01b+TC-02b+自动清理）
  python run.py modelcompare 模型对比（TC-00+TC-80，结果落 model_compare/）
  python run.py clean        仅清理（TC-00+TC-06）
  python run.py 0,8          指定用例（逗号分隔，8=TC-05b独立质检）
"""
import subprocess
import sys
import os
import shutil
import logging
from datetime import datetime, timezone

logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)
logger = logging.getLogger(__name__)

DEFAULT_BASE = "https://demo.example.com"

TESTS = [
    ("TC-00", "test_00_login_check.py", "登录检查（demo_user + 管理员能力）"),
    ("TC-01", "test_01_admin_create_agent.py", "admin 创建信贷报告智能体（7章）"),
    ("TC-01b", "test_01b_admin_create_agent_lite.py", "admin 创建信贷报告智能体（精简2章）"),
    ("TC-02", "test_02_admin_generate_report.py", "admin 生成示例企业信贷报告（7章）"),
    ("TC-02b", "test_02b_admin_generate_report_lite.py", "admin 生成示例企业信贷报告（精简2章）"),
    ("TC-03", "test_03_admin_qc_scoring.py", "admin 质检/评分/重写+验证响应"),
    ("TC-04", "test_04_demo_user_edd_report.py", "用户侧 生成EDD报告"),
    ("TC-05", "test_05_demo_user_qc_scoring.py", "用户侧 EDD 质检/评分/重写+验证响应"),
    ("TC-05b", "test_05b_qc_standalone.py", "独立质检评分重写（可指定对话关键词）"),
    ("TC-06", "test_06_cleanup_agents.py", "环境清理（删智能体+删会话）"),
    ("TC-07", "test_07_user_credit_report.py", "用户侧 生成信贷报告（2章）"),
    ("TC-08", "test_08_user_credit_qc_scoring.py", "用户侧 信贷报告 质检/评分/重写"),
    ("TC-80", "test_80_model_compare.py", "模型对比：各模型生成尽调报告+评分（结果落 model_compare/）"),
]

# 依赖关系
DEPENDS = {
    0: [],        # TC-00 无依赖
    1: [0],       # TC-01 依赖 TC-00
    2: [0],       # TC-01b 依赖 TC-00
    3: [1],       # TC-02 依赖 TC-01
    4: [2],       # TC-02b 依赖 TC-01b
    5: [3],       # TC-03 依赖 TC-02
    6: [0],       # TC-04 依赖 TC-00
    7: [6],       # TC-05 依赖 TC-04
    8: [0],       # TC-05b 依赖 TC-00（只需登录，默认对EDD报告操作但可独立跑）
    9: [0],       # TC-06 依赖 TC-00（只需登录）
    10: [0],      # TC-07 依赖 TC-00（需信贷智能体已存在，套件 2/all 内由 TC-01b 创建）
    11: [10],     # TC-08 依赖 TC-07（复用其报告会话）
    12: [0],      # TC-80 依赖 TC-00
}


def select_env():
    """选择测试环境：默认 or 自定义输入。"""
    logger.info("=" * 56)
    logger.info("  smart-research E2E automation test")
    logger.info("=" * 56)
    logger.info("")
    logger.info("Test environment:")
    logger.info("  [1] %s (default)", DEFAULT_BASE)
    logger.info("  [2] custom input")
    logger.info("")
    inp = input("选择 [1]（回车=默认）: ").strip()

    if inp == "2":
        url = input("请输入环境地址（如 http://1.2.3.4:8080）: ").strip()
        if not url:
            url = DEFAULT_BASE
        if not url.startswith("http"):
            url = "http://" + url
        return url
    return DEFAULT_BASE


def interactive_select():
    """交互式勾选要执行的用例。"""
    logger.info("")
    logger.info("Available test cases:")
    for i, (tc, fname, desc) in enumerate(TESTS):
        deps = DEPENDS.get(i, [])
        dep_str = f"  (deps: {', '.join(TESTS[d][0] for d in deps)})" if deps else ""
        logger.info("  [%d] %s  %s%s", i, tc, desc, dep_str)
    logger.info("  [a] all")
    logger.info("")
    logger.info("Enter numbers, comma/space separated (e.g. 0,1,3 or 0 1 3)")
    logger.info("Press Enter = all, or type a = all")
    inp = input("> ").strip().lower()

    if not inp or inp == "a":
        return list(range(len(TESTS)))

    parts = inp.replace(",", " ").split()
    selected = []
    for p in parts:
        try:
            idx = int(p)
            if 0 <= idx < len(TESTS):
                selected.append(idx)
            else:
                logger.info("  Ignored invalid index: %s", p)
        except ValueError:
            logger.info("  Ignored invalid input: %s", p)

    return selected


def check_dependencies(selected):
    """检查依赖：如果选中的用例缺少依赖项，提示用户补选。

    返回补全后的用例列表（已按依赖顺序排序）。
    """
    selected_set = set(selected)

    # 递归收集所有缺失的依赖
    missing = set()

    def _collect_deps(idx):
        for dep in DEPENDS.get(idx, []):
            if dep not in selected_set:
                missing.add(dep)
            _collect_deps(dep)

    for idx in selected:
        _collect_deps(idx)

    if missing:
        missing_sorted = sorted(missing)
        missing_labels = [f"{TESTS[i][0]}（{TESTS[i][2]}）" for i in missing_sorted]
        logger.info("")
        logger.info("!" * 56)
        logger.info("  The following test cases have unselected dependencies:")
        for idx in selected:
            deps = DEPENDS.get(idx, [])
            missing_deps = [d for d in deps if d in missing]
            if missing_deps:
                dep_labels = ", ".join(TESTS[d][0] for d in missing_deps)
                logger.info("    %s depends on %s", TESTS[idx][0], dep_labels)
        logger.info("")
        logger.info("  Need to add: %s", ", ".join(missing_labels))
        logger.info("!" * 56)
        logger.info("")
        inp = input("是否自动补选依赖用例并按顺序执行？[Y/n] ").strip().lower()
        if inp != "n":
            selected_set.update(missing)
            logger.info("  Added: %s", ", ".join(missing_labels))
        else:
            logger.info("  Warning: missing dependency cases may cause execution failure!")

    # 按依赖顺序排序（拓扑排序）
    ordered = _topo_sort(selected_set)
    return ordered


def _topo_sort(indices):
    """拓扑排序：确保依赖项在前。"""
    result = []
    visited = set()

    def _visit(idx):
        if idx in visited:
            return
        visited.add(idx)
        for dep in DEPENDS.get(idx, []):
            if dep in indices:
                _visit(dep)
        result.append(idx)

    for idx in sorted(indices):
        _visit(idx)

    return result


ARCHIVE_KEEP = 10  # test_runs 归档保留份数（超出自动清理最旧的）


def _archive_run_artifacts(base_url, rc, labels):
    """跑后归档本轮 allure-results + 测试报告.html 到 test_runs/<时间戳>/，保留最近 N 份。

    背景：下一轮 --clean-alluredir 会清空 allure-results，上一轮的失败证据（响应文本/
    截图/页面log）随之丢失——2026-10-13 ftypes6 失败日志因此不可回溯。归档保证任何
    一轮的日志可查。失败不影响测试结果本身。
    """
    try:
        ts = datetime.now(tz=timezone.utc).astimezone().strftime("%Y%m%d-%H%M%S")
        root_dir = os.path.dirname(os.path.abspath(__file__))
        arch = os.path.join(root_dir, "test_runs", ts)
        os.makedirs(arch, exist_ok=True)
        res = os.path.join(root_dir, "allure-results")
        if os.path.isdir(res):
            shutil.copytree(res, os.path.join(arch, "allure-results"), dirs_exist_ok=True)
        rpt = os.path.join(root_dir, "测试报告.html")
        if os.path.isfile(rpt):
            shutil.copy2(rpt, os.path.join(arch, "测试报告.html"))
        with open(os.path.join(arch, "summary.txt"), "w", encoding="utf-8") as fh:
            fh.write(f"时间: {ts}\n环境: {base_url}\n"
                     f"套件: {' -> '.join(labels) if labels else '(无业务用例)'}\n退出码: {rc}\n")
        logger.info("[>] Archived artifacts for this run: test_runs/%s/", ts)
        runs_root = os.path.join(root_dir, "test_runs")
        dirs = sorted(d for d in os.listdir(runs_root)
                      if os.path.isdir(os.path.join(runs_root, d)))
        for old in dirs[:-ARCHIVE_KEEP]:
            shutil.rmtree(os.path.join(runs_root, old), ignore_errors=True)
    except OSError as e:
        logger.info("[>] Archive failed (does not affect test results): %s", e)


def run(selected_indices, base_url, clean=True, gen_report=True, auto_cleanup=True):
    """执行选中的用例。auto_cleanup=True时自动在末尾静默执行TC-06环境清理。"""
    if not selected_indices:
        logger.info("No test case selected, exiting.")
        return 0

    cleanup_idx = 9  # TC-06

    # 分离清理用例和业务用例
    has_explicit_cleanup = cleanup_idx in selected_indices
    cleanup_indices = [i for i in selected_indices if i == cleanup_idx]
    main_indices = [i for i in selected_indices if i != cleanup_idx]

    # 检查依赖并排序（仅业务用例）
    if main_indices:
        ordered = check_dependencies(main_indices)
    else:
        ordered = []

    files = [f"tests/{TESTS[i][1]}" for i in ordered]
    labels = [f"{TESTS[i][0]}" for i in ordered]

    env = os.environ.copy()
    env["E2E_BASE"] = base_url
    # 回归编号：注入测试进程（主链路与静默清理共享）。测试创建的智能体/会话全部
    # 携带此编号，TC-06 清理只删除带编号的数据，其他人/历史数据一律不动。
    run_tag = env.get("E2E_RUN_TAG") or ("E2E" + datetime.now(tz=timezone.utc).astimezone().strftime("%m%d%H%M"))
    env["E2E_RUN_TAG"] = run_tag

    # 执行业务用例（写入allure-results，显示在报告中）
    if files:
        logger.info("")
        logger.info("[>] Target environment: %s", base_url)
        logger.info("[>] Run tag: %s (cleanup only removes agents/sessions carrying this tag)", run_tag)
        logger.info("[>] Execution order: %s", " -> ".join(labels))
        logger.info("[>] %d test case(s) in total", len(files))
        logger.info("")

        cmd = [sys.executable, "-u", "-m", "pytest"] + files + ["-v"]
        if clean:
            cmd.append("--clean-alluredir")

        logger.info("  %s", " ".join(cmd))
        logger.info("  E2E_BASE=%s", base_url)
        logger.info("")

        result = subprocess.run(cmd, env=env)
        rc = result.returncode
    else:
        result = None
        rc = 0

    # 生成报告（仅业务用例结果）
    if gen_report and files:
        report_name = "测试报告.html"
        logger.info("\n%s", "=" * 56)
        logger.info("Generating report...")
        subprocess.run([sys.executable, "gen_report.py"], env=env,
                       capture_output=True, text=True)
        logger.info("Report generated: %s (also saved as a timestamped copy)", report_name)

    # 跑后归档（防下一轮 clean-alluredir 清掉本轮失败证据）
    _archive_run_artifacts(base_url, rc, labels)

    # 静默执行TC-06环境清理（不写入allure-results，不显示在报告中）
    if auto_cleanup or has_explicit_cleanup:
        logger.info("\n%s", "=" * 56)
        logger.info("[>] Cleaning up environment...")
        # -o addopts= 清空 pyproject.toml 的 ini addopts（-v --alluredir=allure-results），
        # 否则禁用 allure 插件后 --alluredir 变 unrecognized arguments → usage error 退出码 4，
        # 静默清理从未真正执行（2026-10-13 实锤：主链路全绿但清理 rc=4，测试数据持续残留）。
        cleanup_cmd = [sys.executable, "-u", "-m", "pytest",
                       f"tests/{TESTS[cleanup_idx][1]}", "-q",
                       "-p", "no:allure_pytest", "--no-header", "--tb=no",
                       "-o", "addopts="]
        cleanup_result = subprocess.run(cleanup_cmd, env=env,
                                        capture_output=True, text=True)
        if cleanup_result.returncode == 0:
            logger.info("[>] Environment cleanup completed")
        else:
            logger.info("[>] Environment cleanup completed (some may have failed, exit code %d)",
                        cleanup_result.returncode)
            # 失败别吞输出：打印尾段便于排查（此前 capture_output 吞掉只剩退出码）
            logger.info("%s", (cleanup_result.stdout or "")[-2000:])
            logger.info("%s", (cleanup_result.stderr or "")[-2000:])

    return rc


def main():
    # 命令行参数模式
    if len(sys.argv) >= 2:
        arg = sys.argv[1].strip().lower()

        if arg == "all":
            base = os.environ.get("E2E_BASE", DEFAULT_BASE)
            logger.info("[>] Running all test cases | environment: %s", base)
            rc = run(list(range(len(TESTS))), base, clean=True, gen_report=True)
            sys.exit(rc)

        if arg == "1":
            base = os.environ.get("E2E_BASE", DEFAULT_BASE)
            rc = run([0, 1, 2, 3], base, clean=True, gen_report=True)
            sys.exit(rc)

        if arg == "2":
            base = os.environ.get("E2E_BASE", DEFAULT_BASE)
            # 用户侧全链：登录 + 信贷智能体 + EDD生成/质检 + 用户侧信贷生成/质检
            rc = run([0, 2, 6, 7, 10, 11], base, clean=True, gen_report=True)
            sys.exit(rc)

        if arg == "lite":
            base = os.environ.get("E2E_BASE", DEFAULT_BASE)
            rc = run([0, 2, 4], base, clean=True, gen_report=True)
            sys.exit(rc)

        if arg == "modelcompare":
            base = os.environ.get("E2E_BASE", DEFAULT_BASE)
            logger.info("[>] Model comparison | environment: %s | models: %s",
                        base, os.environ.get("E2E_COMPARE_MODELS", "model-a,model-b"))
            rc = run([0, 12], base, clean=True, gen_report=True)
            sys.exit(rc)

        if arg == "clean":
            base = os.environ.get("E2E_BASE", DEFAULT_BASE)
            logger.info("[>] Environment cleanup | %s", base)
            rc = run([0, 9], base, clean=False, gen_report=False, auto_cleanup=False)
            sys.exit(rc)

        # 逗号/空格分隔的编号
        all_parts = []
        for p in sys.argv[1:]:
            all_parts.extend(p.replace(",", " ").split())

        selected = []
        for p in all_parts:
            try:
                idx = int(p)
                if 0 <= idx < len(TESTS):
                    selected.append(idx)
            except ValueError:
                pass

        if selected:
            base = os.environ.get("E2E_BASE", DEFAULT_BASE)
            rc = run(selected, base, clean=True, gen_report=True)
            sys.exit(rc)

        logger.info("Unrecognized argument: %s", arg)
        logger.info("Usage: python run.py [all|1|2|lite|modelcompare|clean|0,1,3]")
        sys.exit(1)

    # 交互式模式：先选环境，再选用例
    base = select_env()
    selected = interactive_select()
    rc = run(selected, base, clean=True, gen_report=True)
    sys.exit(rc)


if __name__ == "__main__":
    main()
