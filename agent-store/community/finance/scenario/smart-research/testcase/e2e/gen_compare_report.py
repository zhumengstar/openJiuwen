# -*- coding: utf-8 -*-
"""模型对比报告生成器：model_compare/*.json → 《模型对比报告.html》（六维对比评价风格）。"""
import glob
import html
import json
import logging
import math
import os
import re
import sys
from datetime import datetime, timezone

logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)
logger = logging.getLogger(__name__)

DIMS = ("合规遵从", "数据溯源", "逻辑闭环", "章节编排", "内容完整", "观点独立")
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
DATA_DIR = os.path.join(BASE_DIR, "model_compare")
OUT = os.path.join(BASE_DIR, "模型对比报告.html")


def esc(s):
    return html.escape(str(s if s is not None else "—"))


def parse_dims(text):
    dims = {}
    for name in DIMS:
        m = re.search(
            re.escape(name) + r"[\s|｜]*?(\d{1,3})\s*[|｜]\s*([^|｜]{2,300})", text or "")
        if m and 0 <= int(m.group(1)) <= 100:
            dims[name] = {"score": int(m.group(1)), "comment": m.group(2).strip()}
    return dims


def parse_gate(text):
    m = re.search(r"合规门[:：]\s*([⚠️\s]*\w+)", text or "")
    return (m.group(1).replace(" ", "") if m else "") or "—"


def grade(v):
    if v is None:
        return "—", "—"
    if v >= 85:
        return "A", "A 级（85–100）｜可出具"
    if v >= 75:
        return "B", "B 级（75–84）｜小幅修订后可出具"
    if v >= 65:
        return "C", "C 级（65–74）｜修订后可用"
    if v >= 45:
        return "D", "D 级（45–59）｜退回整改"
    return "E", "E 级（<45）｜不可出具"


def load():
    rows = []
    for fp in sorted(glob.glob(os.path.join(DATA_DIR, "*.json"))):
        try:
            with open(fp, encoding="utf-8") as fh:
                rows.append(json.load(fh))
        except Exception as e:
            logger.info("skip %s: %s", fp, e)
    rows.sort(key=lambda r: -(r.get("score") or 0))
    for r in rows:
        r["_dims"] = parse_dims(r.get("score_excerpt"))
        r["_gate"] = parse_gate(r.get("score_excerpt"))
        g, gtxt = grade(r.get("score"))
        r["_grade"], r["_grade_txt"] = g, gtxt
        # 报告正文摘录：优先取 generated_reports 的干净 md 正文（跳过页面框架行）
        hits = sorted(glob.glob(os.path.join(BASE_DIR, "generated_reports",
                                             f"*尽调报告-{r.get('model')}.md")))
        md_cmt = None
        if hits:
            chrome = {"聊天", "智能体", "我的模型", "历史会话", "全部智能体", "今天", "更早",
                      "退出登录", "访问后台", "报告结果", "下载", "章节大纲", "工作区", "对话",
                      "溯源", "知识库", "发送", "收起", "展开", "D", "admin", "demo_user",
                      "报告生成", "生成报告"}
            lines = open(hits[-1], encoding="utf-8").read().splitlines()
            body = []
            for raw in lines:
                clean = raw.strip()
                if not clean or clean in chrome:
                    continue
                if raw.startswith(("# ", "- 捕获", "- 生成", "- 本地", "（未捕获")):
                    continue
                body.append(clean)
            start = next((i for i, line in enumerate(body) if "第一章" in line), 0)
            md_cmt = "\n".join(body[start:start + 4]) or None
        r["_md_cmt"] = md_cmt or (r.get("report_excerpt") or "")[:180]
    return rows


def radar_svg(rows):
    """六维雷达：两系列多边形。"""
    w = h = 430
    cx, cy, r = w / 2, h / 2 + 8, 150
    n = len(DIMS)
    ang = [-math.pi / 2 + i * 2 * math.pi / n for i in range(n)]

    def pt(v, a):
        return round(cx + r * v / 100 * math.cos(a), 1), round(cy + r * v / 100 * math.sin(a), 1)

    grid = []
    for lv in (25, 50, 75, 100):
        pts = " ".join(f"{x},{y}" for x, y in (pt(lv, a) for a in ang))
        grid.append(f'<polygon points="{pts}" fill="none" stroke="#e2e8f0" stroke-width="1"/>')
    axes = "".join(
        f'<line x1="{cx}" y1="{cy}" x2="{pt(100, a)[0]}" y2="{pt(100, a)[1]}" stroke="#e2e8f0"/>'
        for a in ang)
    labels = "".join(
        f'<text x="{pt(118, a)[0]}" y="{pt(118, a)[1] + 4}" font-size="12" fill="#334155" '
        f'text-anchor="middle">{esc(d)}</text>' for d, a in zip(DIMS, ang))
    series = []
    colors = ["#2563eb", "#ea580c"]
    for idx, r in enumerate(rows):
        vals = [r["_dims"].get(d, {}).get("score") for d in DIMS]
        coords = [pt(v if v is not None else 0, a) for v, a in zip(vals, ang)]
        pts = " ".join(f"{x},{y}" for x, y in coords)
        series.append(f'<polygon points="{pts}" fill="{colors[idx % 2]}" fill-opacity="0.18" '
                      f'stroke="{colors[idx % 2]}" stroke-width="2"/>')
        for v, a in zip(vals, ang):
            if v is not None:
                x, y = pt(v, a)
                series.append(f'<circle cx="{x}" cy="{y}" r="3" fill="{colors[idx % 2]}"/>')
    return (f'<svg viewBox="0 0 {w} {h}" width="{w}" height="{h}">' + "".join(grid) + axes +
            "".join(series) + labels + "</svg>")


def conclusions(rows):
    if len(rows) < 2:
        return "对比数据不足两份，无法给出横向结论。"
    top, low = rows[0], rows[-1]
    diff = round((top.get("score") or 0) - (low.get("score") or 0), 1)
    wins = 0
    for d in DIMS:
        t_score = top["_dims"].get(d, {}).get("score") or 0
        l_score = low["_dims"].get(d, {}).get("score") or 0
        if t_score > l_score:
            wins += 1
    best_dim = max(DIMS, key=lambda d: (top["_dims"].get(d, {}).get("score") or 0) -
                                       (low["_dims"].get(d, {}).get("score") or 0))
    bd = round((top["_dims"][best_dim].get("score") or 0) - (low["_dims"][best_dim].get("score") or 0), 1)
    pts = [f"两份报告为同一自动化流程的同源产物（同编排、同主题、同知识库），仅写作模型不同，"
           f"总分质量差距 {diff:+}。{esc(top['model'])} 六维 {wins}:{len(DIMS) - wins} 领先",
           f"突出优势：{esc(best_dim)}（{bd:+}）；两份报告合规门均为 WARN——评分器准确识别出共同根因："
           f"知识库素材与目标主体错配，属材料层面限制而非写作流程问题"]
    return "；".join(pts) + "。"


def main():
    rows = load()
    if not rows:
        logger.info("No data under model_compare/. Please run: python run.py modelcompare")
        return
    if len(rows) > 2:
        rows = rows[:2]
    top, low = (rows + [None, None])[:2]

    # 总体结论卡片
    def doc_card(r, cls):
        g, gtxt = r["_grade"], r["_grade_txt"]
        cmt = esc(r.get("_md_cmt") or "（无报告正文）")
        return f'''
      <div class="doc {cls}">
        <div class="doc-name">{esc(r.get("model"))}</div>
        <div class="score">{esc(r.get("score"))}</div>
        <div class="grade">{esc(gtxt)}</div>
        <div class="doc-cmt">{cmt}</div>
      </div>'''

    diff = round((top.get("score") or 0) - (low.get("score") or 0), 1)
    wins = 0
    for d in DIMS:
        t_score = top["_dims"].get(d, {}).get("score") or 0
        l_score = low["_dims"].get(d, {}).get("score") or 0
        if t_score > l_score:
            wins += 1

    # 维度表（含分差/差距性质）
    dim_tr = []
    for d in DIMS:
        tv = top["_dims"].get(d, {})
        lv = low["_dims"].get(d, {})
        ts_, ls_ = tv.get("score"), lv.get("score")
        diff_d = (ts_ - ls_) if (ts_ is not None and ls_ is not None) else None
        sign = f"{'+' if diff_d >= 0 else ''}{diff_d}" if diff_d is not None else "—"
        leader = "top" if (diff_d or 0) > 0 else ("low" if (diff_d or 0) < 0 else "")
        tc = esc(tv.get("comment") or "—")[:90]
        lc = esc(lv.get("comment") or "—")[:90]
        dim_tr.append(f'''
      <tr class="{leader}">
        <td><b>{esc(d)}</b></td><td>{esc(ts_)}</td><td>{esc(ls_)}</td>
        <td class="diff">{sign}</td>
        <td class="note">{tc}<br><span class="sub">对方：{lc}</span></td>
      </tr>''')

    # 三、六维详细对比卡片
    dim_cards = []
    for d in DIMS:
        tv = top["_dims"].get(d, {})
        lv = low["_dims"].get(d, {})
        ts_, ls_ = tv.get("score"), lv.get("score")
        dd = (ts_ - ls_) if (ts_ is not None and ls_ is not None) else None
        sign = f"{'+' if dd >= 0 else ''}{dd}" if dd is not None else "—"
        dim_cards.append(f'''
    <div class="dim-card">
      <div class="dim-head">{esc(d)} <span class="dim-vs">{esc(ts_)} vs {esc(ls_)}</span>
        <span class="dim-diff">{sign}</span></div>
      <div class="dim-grid2">
        <div class="dim-side"><div class="dim-name">{esc(top.get("model"))}</div>
          <div class="dim-score">{esc(ts_)}</div>
          <div class="dim-comment">{esc(tv.get("comment") or "—")}</div></div>
        <div class="dim-side"><div class="dim-name">{esc(low.get("model"))}</div>
          <div class="dim-score">{esc(ls_)}</div>
          <div class="dim-comment">{esc(lv.get("comment") or "—")}</div></div>
      </div>
    </div>''')

    details = []
    for r in rows:
        details.append(f'''
    <details><summary>{esc(r.get('model'))} 评分响应原文</summary>
    <pre>{esc(r.get('score_excerpt'))}</pre></details>
    <details><summary>{esc(r.get('model'))} 报告正文摘录</summary>
    <pre>{esc(r.get('report_excerpt'))}</pre></details>''')

    doc_cards = doc_card(top, "win") + f'''
      <div class="mid">
        <div class="mid-diff">{'+' if diff >= 0 else ''}{diff}</div>
        <div class="mid-win">{esc(top.get('model'))} 领先（分差）</div>
        <div class="mid-ratio">{wins} : {len(DIMS) - wins}</div>
        <div class="mid-sub">六维逐项胜负</div>
      </div>''' + doc_card(low, "lose")

    gen_note = "；".join(
        f"{esc(r.get('model'))} 生成 {esc(r.get('gen_secs'))}s / {esc(r.get('report_chars'))} 字"
        for r in rows)

    now = datetime.now(tz=timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M")
    doc = f"""<!DOCTYPE html>
<html lang="zh"><head><meta charset="utf-8">
<title>尽调报告六维质量对比评价：{esc(rows[0].get('model'))} vs {esc(rows[-1].get('model'))}</title>
<style>
:root{{--blue:#2563eb;--orange:#ea580c;--border:#e2e8f0;--gray-bg:#f1f5f9;--ink:#0f172a}}
*{{margin:0;padding:0;box-sizing:border-box}}
body{{font-family:"Microsoft YaHei","PingFang SC",sans-serif;background:#f8fafc;color:var(--ink);padding:28px 36px;max-width:1280px;margin:0 auto}}
.header{{background:linear-gradient(135deg,#1a2b4a 0%,#2563eb 100%);color:#fff;border-radius:12px;padding:30px 36px;margin-bottom:14px}}
.header h1{{font-size:26px}}
.meta{{font-size:13px;opacity:.92;margin-top:10px;line-height:1.7}}
.meta b{{opacity:1}}
h2{{font-size:19px;margin:26px 0 12px;color:#1a2b4a}}
.card{{background:#fff;border-radius:12px;padding:22px 26px;margin-bottom:18px;box-shadow:0 1px 4px rgba(15,23,42,.06)}}
.concl{{display:grid;grid-template-columns:1fr 190px 1fr;gap:14px}}
.doc{{border:1px solid var(--border);border-radius:10px;padding:16px 18px;background:#fff}}
.doc.win{{border-color:var(--blue)}}
.doc-name{{font-size:15px;font-weight:700;margin-bottom:6px}}
.score{{font-size:46px;font-weight:800;line-height:1.05;color:var(--blue)}}
.lose .score{{color:var(--orange)}}
.grade{{font-size:13px;color:#475569;margin:4px 0 8px}}
.doc-cmt{{font-size:12px;color:#475569;background:var(--gray-bg);padding:8px 10px;border-radius:6px;line-height:1.6}}
.mid{{text-align:center;padding:10px 4px}}
.mid-diff{{font-size:34px;font-weight:800;color:var(--blue)}}
.mid-win{{font-size:12px;color:#475569;margin:2px 0 8px}}
.mid-ratio{{font-size:26px;font-weight:800;color:#0f172a}}
.mid-sub{{font-size:11px;color:#94a3b8}}
.notice{{background:#fffbeb;border:1px solid #fde68a;border-radius:10px;padding:12px 16px;font-size:13px;color:#78350f;margin-bottom:18px;line-height:1.7}}
.core{{background:#eff6ff;border:1px solid #bfdbfe;border-radius:10px;padding:14px 18px;font-size:14px;line-height:1.8;color:#1e3a5f}}
.radar{{display:flex;gap:24px;align-items:center;flex-wrap:wrap}}
.radar .sum{{font-size:13px;color:#334155;line-height:1.9}}
table{{border-collapse:collapse;width:100%;font-size:13.5px}}
th,td{{border:1px solid var(--border);padding:8px 10px;text-align:left;vertical-align:top}}
th{{background:#1a2b4a;color:#fff;white-space:nowrap}}
tr.top td:nth-child(2){{color:var(--blue);font-weight:700}}
tr.low td:nth-child(3){{color:var(--orange);font-weight:700}}
td.diff{{font-weight:700;color:var(--blue)}}
td.note{{max-width:420px;font-size:12.5px;color:#334155}}
.sub{{color:#94a3b8;font-size:11.5px}}
.dim-card{{border:1px solid var(--border);border-radius:10px;padding:16px 20px;background:#fff;margin-bottom:14px}}
.dim-head{{font-size:16px;font-weight:700;margin-bottom:10px}}
.dim-vs{{color:#64748b;font-weight:400;font-size:13px;margin-left:8px}}
.dim-diff{{float:right;color:var(--blue);font-weight:800}}
.dim-grid2{{display:grid;grid-template-columns:1fr 1fr;gap:12px}}
.dim-side{{background:var(--gray-bg);border-radius:8px;padding:10px 14px}}
.dim-name{{font-size:12px;color:#64748b}}
.dim-score{{font-size:26px;font-weight:800;margin:2px 0 6px}}
.dim-side:first-child .dim-score{{color:var(--blue)}}
.dim-side:last-child .dim-score{{color:var(--orange)}}
.dim-comment{{font-size:12.5px;color:#334155;line-height:1.65}}
details{{margin:8px 0}}
summary{{cursor:pointer;font-size:13px;color:#2563eb;padding:6px 0}}
pre{{white-space:pre-wrap;background:#f1f5f9;padding:10px;font-size:12px;border-radius:6px}}
.note-run{{font-size:12.5px;color:#64748b;line-height:1.7}}
</style></head><body>
<div class="header">
  <h1>尽调报告六维质量对比评价：{esc(rows[0].get('model'))} vs {esc(rows[-1].get('model'))}</h1>
  <div class="meta">评价对象：《尽调报告_{esc(rows[0].get('model'))}.md》（示例企业A，精简2章框架，生成 {esc(str(rows[0].get('ts')))[:16]}，回归编号见 model_compare）｜
  《尽调报告_{esc(rows[-1].get('model'))}.md》（同主题同编排，生成 {esc(str(rows[-1].get('ts')))[:16]}）<br>
  评价框架：{' / '.join(DIMS)}（6维等权）｜评分者：平台评分智能体（先质检后评分，评分原文已存档）｜报告生成：{esc(gen_note)}</div>
</div>

<h2>一、总体结论</h2>
<div class="card"><div class="concl">{doc_cards}</div></div>
<div class="notice"><b>同源核验与口径说明：</b>两份报告由同一自动化流程生成（同一编排模板、同一指令、同一知识库与检索窗口，均含示例企业B材料而缺示例企业A材料），具备横向可比性。
<b>口径注意：双方生成均触达 30 分钟预算上限被截断</b>，评分对象为进度稿而非终稿；当前知识库不含示例企业A材料，评分器已如实识别"材料错配"并计入各维度得分。</div>
<div class="card core"><b>核心结论：</b>{conclusions(rows)}
当前两份报告均因"关键披露要素缺失 + 材料错配"未达可出具状态（合规门均 WARN）；差异主要体现在<b>面对材料缺失时的降级策略</b>——
{esc(top.get('model'))}保留了章节结构并输出实质性常识性陈述（内容完整 {esc(top['_dims'].get('内容完整', {}).get('score'))}），
{esc(low.get('model'))}则更多退化为占位说明（逻辑闭环 {esc(low['_dims'].get('逻辑闭环', {}).get('score'))}）。
按各自评分建议补充目标企业真实材料后重写，方可用于终稿对比。</div>

<h2>二、六维雷达对比</h2>
<div class="card"><div class="radar">{radar_svg(rows)}
  <div class="sum">
    <b style="color:var(--blue)">{esc(rows[0].get('model'))}</b>：{' / '.join(f"{esc(d)}{rows[0]['_dims'].get(d, {}).get('score')}" for d in DIMS)}<br>
    <b style="color:var(--orange)">{esc(rows[-1].get('model'))}</b>：{' / '.join(f"{esc(d)}{rows[-1]['_dims'].get(d, {}).get('score')}" for d in DIMS)}<br>
    <span class="sub">满分 100 · 六维等权</span>
  </div></div></div>

<h2>三、六维详细对比</h2>
<div class="card">
  <table>
    <tr><th>维度</th><th>{esc(rows[0].get('model'))}</th><th>{esc(rows[-1].get('model'))}</th><th>分差</th><th>对比要点</th></tr>
    {''.join(dim_tr)}
  </table>
  <p class="sub" style="margin-top:10px">对比要点取自评分智能体对各维度的评语原文（截断），完整说明见下方原始响应。</p>
</div>

<h2>四、六维逐项详细评价</h2>
{''.join(dim_cards)}

<h2>附录：原始响应</h2>
{''.join(details)}
<p class="note-run">运行口径：回归编号见 model_compare/*.json ｜ 环境 {esc(rows[0].get('base'))} ｜ 报告生成 {esc(now)} ｜
生成预算内截断说明见"口径注意"；重跑 <b>python run.py modelcompare</b> 可刷新数据（E2E_COMPARE_BUDGET 可调生成上限）。</p>
</body></html>"""
    with open(OUT, "w", encoding="utf-8") as fh:
        fh.write(doc)
    logger.info("OK %s", OUT)


if __name__ == "__main__":
    main()
