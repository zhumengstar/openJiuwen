"""生成中文静态 HTML 测试报告。"""
import base64
import json
import os
import glob
import sys
import logging
from datetime import datetime, timezone

logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)
logger = logging.getLogger(__name__)

RESULTS_DIR = os.path.join(os.path.dirname(__file__), "allure-results")
OUTPUT = os.path.join(os.path.dirname(__file__), "测试报告.html")
# 带时间戳副本：每轮报告独立留档，不互相覆盖（固定名 测试报告.html 始终指向最新一轮）
OUTPUT_TS = os.path.join(os.path.dirname(__file__),
                         f"测试报告_{datetime.now(tz=timezone.utc).astimezone().strftime('%Y%m%d-%H%M%S')}.html")


def load_screenshot(source_name):
    """读取 allure-results 中的截图附件，返回 data URI。"""
    shot_path = os.path.join(RESULTS_DIR, source_name)
    if not os.path.isfile(shot_path):
        return ""
    with open(shot_path, "rb") as img_fh:
        b64 = base64.b64encode(img_fh.read()).decode("ascii")
    ext = os.path.splitext(shot_path)[1].lstrip(".").lower() or "png"
    return f"data:image/{ext};base64,{b64}"


def _walk_steps(child_steps, collected_atts):
    """递归收集 child_steps 各层级的附件到 collected_atts。

    定义在模块级（循环外），收集列表用参数显式传入，
    避免闭包引用循环内变量（G.FNM.02）。
    """
    for step in child_steps:
        collected_atts.extend(step.get("attachments", []))
        _walk_steps(step.get("steps", []), collected_atts)


results = []
for f in glob.glob(os.path.join(RESULTS_DIR, "*-result.json")):
    with open(f, "r", encoding="utf-8") as fh:
        d = json.load(fh)
    # 过滤掉环境清理用例（TC-06），不在报告中显示
    name = d.get("name", "")
    if "cleanup" in name.lower() or "清理" in name or "TC-06" in name:
        continue
    results.append(d)

# 同名用例多次运行时只保留最新一次结果
latest = {}
for d in results:
    key = d.get("name", "")
    if key not in latest or d.get("start", 0) > latest[key].get("start", 0):
        latest[key] = d
results = list(latest.values())

cases = []
for r in results:
    name = r.get("name", "")
    status = r.get("status", "unknown")
    sd = r.get("statusDetails", {})
    message = sd.get("message", "")
    trace = sd.get("trace", "")
    start = r.get("start", 0)
    stop = r.get("stop", 0)
    duration = round((stop - start) / 1000, 2) if stop and start else 0

    labels = {lbl.get("name"): lbl.get("value") for lbl in r.get("labels", [])}
    feature = labels.get("feature", "")
    story = labels.get("story", "")
    severity = labels.get("severity", "normal")
    suite = labels.get("suite", "")
    tags = [lbl.get("value") for lbl in r.get("labels", []) if lbl.get("name") == "tag"]

    # 推断账号：admin 用例 tag 含 admin，否则为员工甲
    if "admin" in tags:
        account = "admin"
    else:
        account = "demo_user"

    # 推断级别：从 tags 取，旧结果无 tag 时按 feature/story 推断
    level = "functional"
    if "smoke" in tags:
        level = "smoke"
    elif "gate" in tags:
        level = "gate"
    elif "acceptance" in tags:
        level = "acceptance"
    elif "e2e" in tags:
        level = "functional"
    elif "admin" in feature.lower() or "问题回归" in feature:
        level = "functional"

    steps = []
    for s in r.get("steps", []):
        s_start, s_stop = s.get("start", 0), s.get("stop", 0)
        steps.append({
            "name": s.get("name", ""),
            "status": s.get("status", ""),
            "duration": round((s_stop - s_start) / 1000, 1) if s_start and s_stop else 0,
        })

    screenshots, report_texts = [], []

    all_atts = list(r.get("attachments", []))
    _walk_steps(r.get("steps", []), all_atts)

    for a in all_atts:
        source = a.get("source", "")
        if a.get("type", "").startswith("image/") or source.endswith((".png", ".jpg", ".jpeg", ".webp")):
            src = load_screenshot(source)
            if src:
                screenshots.append({"name": a.get("name", "截图"), "src": src})
        elif a.get("type", "").startswith("text/") or source.endswith(".txt"):
            path = os.path.join(RESULTS_DIR, source)
            try:
                with open(path, encoding="utf-8") as af:
                    report_texts.append({"name": a.get("name", "报告内容"), "text": af.read()})
            except OSError:
                pass

    def _fmt_ts(ms):
        try:
            return datetime.fromtimestamp(ms / 1000).strftime("%H:%M:%S")
        except (TypeError, ValueError, OSError):
            return ""

    cases.append({
        "name": name, "status": status, "message": message,
        "trace": trace, "duration": duration, "feature": feature,
        "story": story, "severity": severity, "suite": suite, "steps": steps,
        "screenshots": screenshots, "report_texts": report_texts,
        "time_start": _fmt_ts(start), "time_stop": _fmt_ts(stop),
        "description": r.get("description", ""),
        "account": account, "level": level,
    })

# 按账号分组
ACCOUNT_NAMES = {"demo_user": "统一测试账号", "admin": "admin账号"}

groups = {}
for c in cases:
    key = c["account"]
    groups.setdefault(key, []).append(c)

sorted_groups = []
for acc in ["demo_user", "admin"]:
    if acc in groups:
        sorted_groups.append((acc, groups[acc]))

# 统计
total = len(cases)
passed = sum(1 for c in cases if c["status"] == "passed")
failed = sum(1 for c in cases if c["status"] == "failed")
broken = sum(1 for c in cases if c["status"] == "broken")
skipped = sum(1 for c in cases if c["status"] == "skipped")
total_duration = sum(c["duration"] for c in cases)
pass_rate = f"{passed/total*100:.1f}%" if total else "0%"

sev_map = {"critical": "严重", "normal": "普通", "minor": "轻微", "blocker": "阻塞", "trivial": "琐碎"}
status_map = {"passed": "通过", "failed": "失败", "broken": "异常", "skipped": "跳过", "unknown": "未知"}
status_color = {"passed": "#28a745", "failed": "#dc3545", "broken": "#fd7e14",
                "skipped": "#6c757d", "unknown": "#adb5bd"}
sev_order = {"blocker": 0, "critical": 1, "normal": 2, "minor": 3, "trivial": 4}


def esc(text):
    return str(text).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace('"', "&quot;")

# 生成每个分组块 HTML（按账号）
feature_blocks = ""
for acc, group_cases in sorted_groups:
    group_name = ACCOUNT_NAMES.get(acc, acc)
    fp = sum(1 for c in group_cases if c["status"] == "passed")
    ff = sum(1 for c in group_cases if c["status"] == "failed")
    fb = sum(1 for c in group_cases if c["status"] == "broken")
    fs = sum(1 for c in group_cases if c["status"] == "skipped")

    case_rows = ""
    for i, c in enumerate(sorted(group_cases, key=lambda x: (sev_order.get(x["severity"], 9), x["name"])), 1):
        sc = status_color.get(c["status"], "#999")
        sl = status_map.get(c["status"], c["status"])
        sev_cn = sev_map.get(c["severity"], c["severity"])

        steps_html = ""
        if c["steps"]:
            steps_html = '<div class="steps">'
            for s in c["steps"]:
                ss = status_color.get(s["status"], "#999")
                sl2 = status_map.get(s["status"], s["status"])
                sdur = s.get("duration", 0)
                sdur_html = f'<span class="step-dur">{sdur:.0f}s</span>' if sdur else ''
                steps_html += (
                    f'<div class="step"><span class="step-dot" style="background:{ss}"></span>'
                    f'<span class="step-name">{esc(s["name"])}</span>{sdur_html}'
                    f'<span class="step-status" style="color:{ss}">{sl2}</span></div>'
                )
            steps_html += '</div>'

        err_html = ""
        if c["status"] in ("failed", "broken"):
            if c.get("description"):
                err_html += (
                    f'<div class="expect-box"><div class="expect-title">预期结果</div>'
                    f'<pre>{esc(c["description"])}</pre></div>'
                )
            if c["message"]:
                err_html += (
                    f'<div class="actual-box"><div class="actual-title">实际结果</div>'
                    f'<pre>{esc(c["message"][:800])}</pre></div>'
                )
            if c["trace"]:
                err_html += (
                    f'<div class="trace-box"><div class="trace-title">堆栈跟踪</div>'
                    f'<pre>{esc(c["trace"][:1200])}</pre></div>'
                )
        elif c["message"]:
            err_html = (
                f'<div class="error-box"><div class="error-title">错误信息</div>'
                f'<pre>{esc(c["message"][:800])}</pre></div>'
            )

        shots_html = ""
        if c["screenshots"]:
            shots_html = '<div class="shots"><div class="shots-title">用例截图</div><div class="shots-grid">'
            for sh in c["screenshots"]:
                shots_html += (
                    f'<figure class="shot">'
                    f'<img src="{sh["src"]}" alt="{esc(sh["name"])}" loading="lazy" '
                    f'onclick="showShot(this)" onerror="this.parentElement.style.display=\'none\'">'
                    f'<figcaption>{esc(sh["name"])}</figcaption></figure>'
                )
            shots_html += '</div></div>'

        shot_badge = '<span class="shot-badge">📷</span>' if c["screenshots"] else ''

        texts_html = ""
        for t in c.get("report_texts", []):
            body = t["text"][:5000]
            tail = '…（已截断）' if len(t["text"]) > 5000 else ''
            texts_html += (
                f'<details class="report-text"><summary>📄 {esc(t["name"])}'
                f'（共 {len(t["text"])} 字符，点击展开完整内容）</summary>'
                f'<pre>{esc(body)}{tail}</pre></details>'
            )

        time_html = ""
        if c.get("time_start"):
            time_html = (
                f'<div class="case-time">🕒 执行时间 {c["time_start"]} ~ {c["time_stop"]}'
                f' ｜ 耗时 {c["duration"]:.0f}s</div>'
            )

        case_rows += f"""
        <div class="case-row" id="case-{acc}-{i}">
          <div class="case-main" onclick="this.parentElement.classList.toggle('expanded')">
            <span class="case-num">#{i}</span>
            <span class="case-status-badge" style="background:{sc}">{sl}</span>
            <span class="case-sev" style="background:{'#fff3cd' if sev_cn=='严重' else '#e9ecef'}">{esc(sev_cn)}</span>
            <span class="case-name">{esc(c["name"])}</span>
            {shot_badge}
            <span class="case-dur">{c["duration"]:.1f}s</span>
            <span class="expand-icon">+</span>
          </div>
          <div class="case-detail">
            {f'<div class="case-story"><strong>Story：</strong>{esc(c["story"])}</div>' if c["story"] else ''}
            {time_html}
            {steps_html}
            {err_html}
            {shots_html}
            {texts_html}
          </div>
        </div>"""

    feature_blocks += f"""
    <div class="feature-block">
      <div class="feature-header" onclick="this.parentElement.classList.toggle('collapsed')">
        <span class="feat-icon">📁</span>
        <span class="feat-name">{esc(group_name)}</span>
        <div class="feat-stats">
          <span class="stat-p">{fp} 通过</span>
          <span class="stat-f">{ff} 失败</span>
          {f'<span class="stat-b">{fb} 异常</span>' if fb else ''}
          {f'<span class="stat-s">{fs} 跳过</span>' if fs else ''}
          <span class="stat-t">共 {len(group_cases)}</span>
        </div>
        <span class="collapse-icon">−</span>
      </div>
      <div class="feature-body">
        {case_rows}
      </div>
    </div>"""

now = datetime.now(tz=timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M:%S")

html = f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>smart-research E2E 测试报告</title>
<style>
*{{margin:0;padding:0;box-sizing:border-box}}
body{{font-family:-apple-system,"Microsoft YaHei","PingFang SC",sans-serif;background:#f0f2f5;color:#333;line-height:1.6}}
.container{{max-width:1280px;margin:0 auto;padding:24px}}
.header{{background:linear-gradient(135deg,#1a1a2e 0%,#16213e 50%,#0f3460 100%);color:#fff;padding:36px 40px;border-radius:14px;margin-bottom:24px;position:relative;overflow:hidden}}
.header::after{{content:"";position:absolute;right:-40px;top:-40px;width:200px;height:200px;background:rgba(255,255,255,0.05);border-radius:50%}}
.header h1{{font-size:26px;margin-bottom:6px;letter-spacing:1px}}
.header .sub{{opacity:0.75;font-size:13px}}
.stats{{display:grid;grid-template-columns:repeat(5,1fr);gap:16px;margin-bottom:24px}}
.stat-card{{background:#fff;padding:22px 16px;border-radius:12px;box-shadow:0 2px 12px rgba(0,0,0,0.06);text-align:center;transition:transform 0.2s}}
.stat-card:hover{{transform:translateY(-2px)}}
.stat-card .num{{font-size:36px;font-weight:700;line-height:1.2}}
.stat-card .label{{font-size:13px;color:#888;margin-top:6px}}
.stat-card.total .num{{color:#333}}
.stat-card.pass .num{{color:#28a745}}
.stat-card.fail .num{{color:#dc3545}}
.stat-card.rate .num{{color:#0f3460;font-size:28px}}
.stat-card.time .num{{color:#6f42c1;font-size:24px}}
.filter-bar{{background:#fff;padding:14px 20px;border-radius:10px;margin-bottom:16px;box-shadow:0 2px 8px rgba(0,0,0,0.04);display:flex;gap:16px;align-items:center;flex-wrap:wrap}}
.filter-bar label{{font-size:13px;color:#666;cursor:pointer;display:flex;align-items:center;gap:4px}}
.filter-bar input[type="checkbox"]{{accent-color:#0f3460}}
.feature-block{{margin-bottom:12px;transition:all 0.3s}}
.feature-block.collapsed .feature-body{{display:none}}
.feature-header{{background:#fff;padding:14px 20px;border-radius:10px 10px 0 0;cursor:pointer;display:flex;align-items:center;gap:12px;box-shadow:0 2px 8px rgba(0,0,0,0.04);border-left:4px solid #0f3460;transition:background 0.2s}}
.feature-header:hover{{background:#f8f9fa}}
.feat-icon{{font-size:18px}}
.feat-name{{font-size:15px;font-weight:600;flex:1}}
.feat-stats{{font-size:13px;display:flex;gap:10px}}
.stat-p{{color:#28a745}}.stat-f{{color:#dc3545}}.stat-b{{color:#fd7e14}}.stat-s{{color:#6c757d}}.stat-t{{color:#888}}
.collapse-icon{{font-size:18px;color:#999;font-weight:700}}
.feature-body{{background:#fff;border-radius:0 0 10px 10px;box-shadow:0 2px 8px rgba(0,0,0,0.04)}}
.case-row{{border-bottom:1px solid #f0f0f0}}
.case-row:last-child{{border-bottom:none}}
.case-main{{display:flex;align-items:center;gap:10px;padding:12px 20px;cursor:pointer;transition:background 0.15s}}
.case-main:hover{{background:#f8f9fa}}
.case-num{{font-size:12px;color:#999;min-width:28px}}
.case-status-badge{{padding:2px 10px;border-radius:12px;color:#fff;font-size:11px;font-weight:600;min-width:44px;text-align:center}}
.case-sev{{padding:2px 8px;border-radius:4px;font-size:11px;font-weight:500}}
.case-name{{font-size:14px;font-weight:500;flex:1}}
.case-dur{{font-size:12px;color:#999;min-width:50px;text-align:right}}
.expand-icon{{font-size:16px;color:#ccc;font-weight:700;min-width:20px;text-align:center}}
.case-row.expanded .expand-icon{{transform:rotate(45deg)}}
.case-detail{{display:none;padding:0 20px 14px 58px}}
.case-row.expanded .case-detail{{display:block}}
.case-story{{font-size:13px;color:#666;margin-bottom:8px}}
.steps{{margin-bottom:8px}}
.step{{display:flex;align-items:center;gap:8px;padding:5px 0;font-size:13px}}
.step-dot{{width:8px;height:8px;border-radius:50%;flex-shrink:0}}
.step-name{{color:#555;flex:1}}
.step-status{{font-size:12px;font-weight:600}}
.error-box{{margin-top:8px;padding:10px 14px;background:#fff5f5;border-radius:8px;border-left:3px solid #dc3545}}
.error-title{{font-size:12px;font-weight:600;color:#dc3545;margin-bottom:4px}}
.error-box pre{{white-space:pre-wrap;word-break:break-all;font-size:12px;color:#c0392b;font-family:Consolas,monospace}}
.expect-box{{margin-top:8px;padding:10px 14px;background:#f0fff4;border-radius:8px;border-left:3px solid #28a745}}
.expect-title{{font-size:12px;font-weight:600;color:#28a745;margin-bottom:4px}}
.expect-box pre{{white-space:pre-wrap;word-break:break-all;font-size:12px;color:#1a7a3c;font-family:Consolas,"Microsoft YaHei",monospace}}
.actual-box{{margin-top:8px;padding:10px 14px;background:#fff5f5;border-radius:8px;border-left:3px solid #dc3545}}
.actual-title{{font-size:12px;font-weight:600;color:#dc3545;margin-bottom:4px}}
.actual-box pre{{white-space:pre-wrap;word-break:break-all;font-size:12px;color:#c0392b;font-family:Consolas,monospace}}
.trace-box{{margin-top:8px;padding:10px 14px;background:#f8f9fa;border-radius:8px;border-left:3px solid #6c757d}}
.trace-title{{font-size:12px;font-weight:600;color:#6c757d;margin-bottom:4px}}
.trace-box pre{{white-space:pre-wrap;word-break:break-all;font-size:11px;color:#666;font-family:Consolas,monospace;max-height:200px;overflow:auto}}
.shots{{margin-top:10px}}
.shots-title{{font-size:12px;font-weight:600;color:#0f3460;margin-bottom:6px}}
.shots-grid{{display:flex;gap:12px;flex-wrap:wrap}}
.shot{{border:1px solid #e3e6ea;border-radius:8px;overflow:hidden;background:#fafbfc}}
.shot img{{display:block;width:420px;max-width:100%;cursor:zoom-in;border-bottom:1px solid #eee}}
.shot figcaption{{font-size:11px;color:#888;padding:4px 8px}}
.shot-badge{{font-size:13px}}
.step-dur{{font-size:11px;color:#aaa;min-width:40px;text-align:right}}
.case-time{{font-size:12px;color:#666;margin-bottom:6px}}
.report-text{{margin-top:8px;border:1px solid #e3e6ea;border-radius:8px;background:#fbfcfd}}
.report-text summary{{cursor:pointer;font-size:13px;color:#0f3460;padding:8px 12px;user-select:none}}
.report-text pre{{white-space:pre-wrap;word-break:break-all;font-size:12px;color:#444;max-height:400px;overflow:auto;padding:10px 14px;border-top:1px solid #eee;font-family:Consolas,"Microsoft YaHei",monospace}}
.lightbox{{display:none;position:fixed;inset:0;background:rgba(0,0,0,0.85);z-index:999;justify-content:center;align-items:center;cursor:zoom-out}}
.lightbox.show{{display:flex}}
.lightbox img{{max-width:96vw;max-height:94vh;border-radius:6px;box-shadow:0 8px 40px rgba(0,0,0,0.6)}}
.footer{{text-align:center;padding:28px;color:#999;font-size:13px}}
</style>
</head>
<body>
<div class="container">
  <div class="header">
    <h1>smart-research E2E 自动化测试报告</h1>
    <div class="sub">生成时间：{now} &nbsp;|&nbsp; 目标环境：{os.environ.get('E2E_BASE', 'https://smart-research.demo.example.com')} &nbsp;|&nbsp; 测试账号：admin / demo_user</div>
  </div>

  <div class="stats">
    <div class="stat-card total"><div class="num">{total}</div><div class="label">总用例数</div></div>
    <div class="stat-card pass"><div class="num">{passed}</div><div class="label">通过</div></div>
    <div class="stat-card fail"><div class="num">{failed + broken}</div><div class="label">失败</div></div>
    <div class="stat-card rate"><div class="num">{pass_rate}</div><div class="label">通过率</div></div>
    <div class="stat-card time"><div class="num">{total_duration:.0f}s</div><div class="label">总耗时</div></div>
  </div>

  <div class="filter-bar">
    <span style="font-size:13px;color:#666;font-weight:600">筛选：</span>
    <label><input type="checkbox" checked onchange="filterStatus('passed',this.checked)"> ✅ 通过</label>
    <label><input type="checkbox" checked onchange="filterStatus('failed',this.checked)"> ❌ 失败</label>
    <label><input type="checkbox" checked onchange="filterStatus('broken',this.checked)"> ⚠️ 异常</label>
    <label><input type="checkbox" checked onchange="filterStatus('skipped',this.checked)"> ⏭️ 跳过</label>
    <label style="margin-left:auto"><input type="checkbox" id="expandAll" onchange="toggleAll(this.checked)"> 展开全部</label>
  </div>

  {feature_blocks}

  <div class="footer">smart-research E2E 测试框架 &nbsp;|&nbsp; Playwright + pytest + Allure &nbsp;|&nbsp; {now[:10]}</div>
</div>

<div class="lightbox" id="lightbox" onclick="this.classList.remove('show')">
  <img id="lightbox-img" src="" alt="用例截图放大">
</div>

<script>
function showShot(img) {{
  const lb = document.getElementById('lightbox');
  document.getElementById('lightbox-img').src = img.src;
  lb.classList.add('show');
}}
document.addEventListener('keydown', e => {{
  if (e.key === 'Escape') document.getElementById('lightbox').classList.remove('show');
}});
function filterStatus(status, show) {{
  document.querySelectorAll('.case-row').forEach(row => {{
    const badge = row.querySelector('.case-status-badge');
    if (!badge) return;
    const map = {{'通过':'passed','失败':'failed','异常':'broken','跳过':'skipped'}};
    const s = map[badge.textContent.trim()] || 'unknown';
    if (s === status) row.style.display = show ? '' : 'none';
  }});
}}
function toggleAll(expand) {{
  document.querySelectorAll('.case-row').forEach(row => {{
    if (expand) row.classList.add('expanded');
    else row.classList.remove('expanded');
  }});
}}
</script>
</body>
</html>"""

with open(OUTPUT, "w", encoding="utf-8") as f:
    f.write(html)
try:
    with open(OUTPUT_TS, "w", encoding="utf-8") as f:
        f.write(html)
except OSError:
    pass

logger.info("Report generated: %s", OUTPUT)
logger.info("Timestamped copy: %s", OUTPUT_TS)
logger.info("Total: %s | passed: %s | failed: %s | broken: %s | skipped: %s | pass rate: %s",
            total, passed, failed, broken, skipped, pass_rate)
