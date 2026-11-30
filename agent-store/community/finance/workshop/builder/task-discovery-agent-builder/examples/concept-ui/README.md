# 「找事」场景概念机

这是 Task Discovery Agent Builder 的本地交互式演示端，提供两个互不覆盖的入口：

- `/`：现有找人、找事、日程查询概念机，保留 Agent、多轮会话和来源回指能力；
- `/joint-review`：FEAT-014/015 的联创复盘演示页，用“人员知识准备 → 找人决策 →
  找事衔接 → 日程交接”串起 Excel 多表知识构建、图谱知识使用、人物相关任务和
  日程交接预览。

联创演示包含八阶段知识构建轨迹、完整指标、可筛选人物组织子图、来源证据、固定
Knowledge Probe，以及三个确定的人物/关系查询。歧义结果不会自动选人，必须由用户
明确确认后，才以稳定 `person_id` 进入找事和日程预览。

## 启动（零第三方依赖）

仓库根目录：

```powershell
$env:PYTHONUTF8='1'
python community/finance/workshop/builder/task-discovery-agent-builder/examples/concept-ui/server.py
# 原概念机：http://127.0.0.1:8799/
# 联创演示：http://127.0.0.1:8799/joint-review
```

仅绑定 `127.0.0.1` 回环地址；端口号可作为位置参数传入，例如
`python .../server.py 18112`。建议录制使用 1920×1080、浏览器缩放 100%。

## 内置数据面场景

| 预设 | 演示重点 |
| --- | --- |
| ① 正常日 | 定时+未定时混合条目；四要素渲染与证据定位 |
| ② 数据源断连 | Answer 级 degraded 与缺口说明（不伪装完整） |
| ③ 联创复盘 | 知识准备、找人歧义决策、人物相关任务、日程交接预览 |

冻结时钟锚点为 2026-09-01（服务内置，保证演示结果可复现）。

## 边界提醒

- 本目录是**概念展示资产**，不是生产知识图谱、任意 Excel 解析器或生产 Web 服务；
- `knowledge-build-trace/v1`、`joint-review-story/v1` 和故事跳转参数均为
  FEAT-014/015 内部演示契约，不是 Base/shared 公共契约；
- 日程区域只生成待集成预览，不调用 Scheduling Builder，也不伪装已创建会议；
- 全部记录为合成脱敏样例；页面和 API 不展示绝对路径、凭据或真实人员信息。
