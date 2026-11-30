# smart-research E2E 自动化测试

基于 **Playwright + pytest + Allure** 的端到端自动化测试框架，覆盖**登录检查**、**信贷报告智能体创建**、**信贷报告生成**、**信贷报告质检评分**、**EDD增强尽调报告生成**与**环境清理**主链路，及**用户侧信贷报告链路（TC-07/08）**与**多模型对比（TC-80）**。

> 账号约定：自动化**统一使用 demo_user 账号**（具备管理员权限，口令由运行环境注入），不再触碰 admin / 历史个人账号。
> 安全清理约定：每轮自动化持有**回归编号**（E2E_RUN_TAG），创建的智能体/会话全部携带标记，清理**只删除带本轮编号的数据**——其他人或历史生成的数据一律不动（详见下文"回归编号与安全清理"）。
> 脱敏约定：本仓代码与文档**零真实值**——企业名/工单号/IP/账号均为占位符，真实值经环境变量注入（E2E_COMPANY / E2E_TICKET_NO / E2E_USERNAME 等）；数据与报告目录不入库。

> 报告特性：**每个步骤都记录执行结果**；步骤失败或结果不符预期时，自动附带**失败截图 + 页面文本 log**，便于定位。

## 项目结构

```
smart-research-e2e/
├── tests/                                  # 测试用例
│   ├── conftest.py                        # 共享 fixture（浏览器/登录/登录状态检查/自动截图）
│   ├── flows.py                           # 共享流程 + 步骤记录(do_step/check_step) + 清理定位
│   ├── login_state.py                     # 登录状态共享（TC-00 设置，fixture 读取决定是否跳过）
│   ├── test_00_login_check.py             # TC-00 登录检查（demo_user + 管理员能力，失败则后续全跳过）
│   ├── test_01_admin_create_agent.py       # TC-01 创建智能体（7章）
│   ├── test_01b_admin_create_agent_lite.py  # TC-01b 创建智能体（精简2章）
│   ├── test_02_admin_generate_report.py    # TC-02 生成示例企业信贷报告（7章）
│   ├── test_02b_admin_generate_report_lite.py # TC-02b 生成报告（精简2章）
│   ├── test_03_admin_qc_scoring.py         # TC-03 质检/评分/重写（含响应验证）
│   ├── test_04_demo_user_edd_report.py   # TC-04 生成EDD报告（工单取数）
│   ├── test_05_demo_user_qc_scoring.py   # TC-05 EDD 质检/评分/重写（含响应验证）
│   ├── test_05b_qc_standalone.py           # TC-05b 独立质检评分重写（可指定对话关键词）
│   ├── test_06_cleanup_agents.py            # TC-06 环境清理（按回归编号+登记ID精确删除，静默执行）
│   ├── test_07_user_credit_report.py        # TC-07 用户侧（demo_user）生成信贷报告
│   ├── test_08_user_credit_qc_scoring.py    # TC-08 用户侧信贷报告质检/评分/重写
│   ├── test_80_model_compare.py             # TC-80 模型对比（model-a vs model-b）
│   └── fixtures/
│       └── test_prospectus.pdf            # （备用）精要报告测试 PDF
├── e2e_state/                               # 本轮回归登记（sessionId+标题+智能体UUID，运行时生成，已 gitignore，供 TC-06 按 ID 清理）
├── test_runs/                               # 每轮归档的 allure-results+报告快照（保留 10 份，已 gitignore）
├── model_compare/                           # TC-80 模型对比数据（运行时生成，已 gitignore，评分原文不入库）
├── model_compare_dd/                        # 7章尽调模型对比数据（同上；_stalled_evidence/ 为停滞证据存档）
├── screenshots/                            # 用例结束截图（运行时生成，已 gitignore）
├── generated_reports/                      # 报告正文 .md（运行时生成，已 gitignore）
├── allure-results/                         # Allure 原始数据（运行时生成，已 gitignore）
├── gen_report.py                           # 中文静态 HTML 报告生成器（目标环境从 E2E_BASE 读取，产出带时间戳副本）
├── gen_compare_report.py                   # 模型对比报告生成器（model_compare/*.json → 模型对比报告.html）
├── dd_model_compare.py                      # 7章尽调双模型对比脚本（工单号指令，结果落 model_compare_dd/）
├── edd_model_compare.py                      # EDD 路线对比脚本（暂缓：对话级模型下拉无目标模型，见运维手册）
├── run.py                                  # 测试执行入口（交互式选环境+勾选+依赖检查+自动清理）
├── run_bg.py                               # 后台进程启动器（规避 PowerShell 冲突）
├── utf8.ps1                                # PowerShell UTF-8 编码预设
├── pyproject.toml                          # Python 依赖 + pytest 配置
└── 测试报告.html                            # 最终 HTML 报告（python gen_report.py 生成）
```

## 部署安装

### 前置条件
- Python >= 3.11
- Playwright Chromium 浏览器
- 目标环境：smart-research 平台（通过 `E2E_BASE` 环境变量指定）

### 步骤

```bash
cd /path/to/project
pip install -e .
playwright install chromium
```

## 环境变量

| 变量 | 默认值 | 说明 |
|---|---|---|
| `E2E_BASE` | `https://demo.example.com` | 目标平台地址（交互式可自定义） |
| `E2E_USERNAME` | `demo_user` | 登录用户名（**自动化统一账号，具备管理员权限**） |
| `E2E_PASSWORD` | `__YOUR_PASSWORD__` | 登录密码 |
| `E2E_ADMIN_USERNAME` | `demo_user` | 管理侧登录用户名（与用户侧同一账号） |
| `E2E_ADMIN_PASSWORD` | `__YOUR_PASSWORD__` | 管理侧登录密码 |
| `E2E_RUN_TAG` | 自动生成（`E2E+月日时分`） | 回归编号：run.py 自动注入，一般无需手动设置 |
| `E2E_COMPANY` | `示例企业` | 报告主题企业（生成指令中的企业名，真实值经环境变量注入） |
| `E2E_REPORT_TIMEOUT` | `900` | 报告生成等待上限（秒） |
| `E2E_SESSION_KEYWORD` | 本轮回归编号 | TC-05b 独立质检：指定对话关键词（精确匹配） |
| `E2E_CREDIT_SESSION_KW` | 本轮登记标题 | TC-08 信贷会话定位关键词（一般不用设） |
| `E2E_COMPARE_MODELS` | `model-a,model-b` | TC-80 对比模型（编排页「写作模型」下拉显示名） |
| `E2E_WS_EXTRA` | `180` | 质检/评分响应到达轮询的追加时长（秒，94 模型慢时调大） |

## 用例与执行

### 一句话执行

```bash
python run.py all      # 全部用例 + 自动清理 + 生成报告
```

### 分类执行

```bash
python run.py 1         # admin链（TC-00~TC-03）+ 自动清理
python run.py 2         # 用户侧全链（TC-00+01b+04+05+07+08，demo_user）+ 自动清理
python run.py lite      # 精简版（TC-00+TC-01b+TC-02b）+ 自动清理
python run.py modelcompare  # 模型对比（TC-00+TC-80，产出 模型对比报告.html）
python run.py clean     # 仅登录+清理（按本轮回归编号；可先用 E2E_RUN_TAG 指定历史编号）
python run.py           # 交互式选环境+勾选用例
```

### 独立质检评分

```bash
# 默认：对EDD报告执行质检评分重写
python -m pytest tests/test_05b_qc_standalone.py -v

# 指定对话关键词（如对示例企业信贷报告会话执行）
$env:E2E_SESSION_KEYWORD="示例企业"; python -m pytest tests/test_05b_qc_standalone.py -v
```

### 交互式模式

```
========================================================
  smart-research E2E 自动化测试
========================================================

测试环境：
  [1] https://demo.example.com（默认）
  [2] 自定义输入
选择 [1]（回车=默认）:

可用用例：
  [0] TC-00  登录检查（demo_user + 管理员能力）  (依赖: TC-00)
  [1] TC-01  创建信贷报告智能体（7章）  (依赖: TC-00)
  [2] TC-01b 创建信贷报告智能体（精简2章）  (依赖: TC-00)
  [3] TC-02  生成示例企业信贷报告（7章）  (依赖: TC-01)
  [4] TC-02b 生成示例企业信贷报告（精简2章）  (依赖: TC-01b)
  [5] TC-03  质检/评分/重写  (依赖: TC-02)
  [6] TC-04  生成EDD报告  (依赖: TC-00)
  [7] TC-05  EDD 质检/评分/重写  (依赖: TC-04)
  [8] TC-05b 独立质检评分重写（可指定对话关键词）  (依赖: TC-00)
  [9] TC-06  环境清理  (依赖: TC-00，静默执行)
  [10] TC-07 用户侧生成信贷报告  (依赖: TC-01b)
  [11] TC-08 用户侧质检/评分/重写  (依赖: TC-07)
  [12] TC-80 模型对比  (依赖: TC-00)
  [a] 全部
  输入编号，逗号/空格分隔（如 0,1,3 或 0 1 3）
>
```

选中用例若有依赖未选，脚本提示补选并自动按拓扑排序执行。每次执行自动追加TC-06环境清理。

### 用例清单

| 编号 | 标题 | 账号 | 级别 | 说明 |
|---|---|---|---|---|
| TC-00 | 登录检查 | demo_user | blocker | 验证 demo_user 登录 + 管理后台可达（管理员能力），失败则后续用例全部跳过 |
| TC-01 | 创建信贷报告智能体 | demo_user | critical | 前置清理→建智能体(7章+尽调技能+全套高级配置)→发布，**名称带回归编号** |
| TC-01b | 创建信贷报告智能体（精简） | demo_user | normal | 精简版：仅2章节，其余配置相同，快速验证主链路 |
| TC-02 | 生成示例企业信贷报告 | demo_user | critical | 资源管理→选智能体→生成示例企业信贷报告→验证7章 |
| TC-02b | 生成示例企业信贷报告（精简） | demo_user | normal | 精简版：验证2章，报告生成时间大幅缩短 |
| TC-03 | 信贷报告质检评分重写 | demo_user | critical | 按登记标题打开会话→工作区输入质检/评分/重写→验证响应内容 |
| TC-04 | 生成EDD报告 | demo_user | critical | 选EDD智能体+工单号生成EDD报告→验证报告已生成 |
| TC-05 | EDD报告质检评分重写 | demo_user | critical | 按登记标题打开会话→工作区输入质检/评分/重写→验证响应内容 |
| TC-05b | 独立质检评分重写 | demo_user | critical | 可单独执行，默认对本轮回归会话，`E2E_SESSION_KEYWORD` 可指定关键词 |
| TC-06 | 环境清理 | demo_user | normal | **按回归编号/登记标题精确删除本轮智能体与会话**，其他人/历史数据零接触，每次自动静默执行 |
| TC-07 | 用户侧生成信贷报告 | demo_user | critical | 用户工作台选信贷智能体→生成→验证2章齐全 |
| TC-08 | 用户侧信贷质检/评分/重写 | demo_user | critical | 右侧对话框顺序发送 质检/评分/重写，响应到达断言+整页截图 |
| TC-80 | 模型对比 | demo_user | normal | 各模型（默认 model-a / model-b）各生成一份尽调报告+评分，结果落 `model_compare/`，`gen_compare_report.py` 出对比 HTML |

### 补充冒烟用例（未注册进套件，pytest 直跑）

| 编号 | 用例 | 命令 |
|---|---|---|
| TC-90 | 站点可达与登录页展示 | `python -m pytest tests/test_90_smoke_basic.py -v` |
| TC-91 | 错误密码登录被拒绝 | 同上（同文件 4 条一起跑） |
| TC-92 | 用户登录工作台可用 | 同上 |
| TC-93 | 管理侧登录后台可用 | 同上 |

| 分类 | 命令 | 用例项 |
|---|---|---|
| 全部 | `python run.py all` | 15（含 TC-80 双模型、TC-06 双清理）+自动清理 |
| admin 链 | `python run.py 1` | 4+自动清理 |
| 精简 | `python run.py lite` | 3+自动清理 |
| 用户侧全链 | `python run.py 2` | 6+自动清理 |
| 模型对比 | `python run.py modelcompare` | 3（双模型各一份） |
| 仅清理 | `python run.py clean` | 2 |

### 依赖关系

```
TC-00（登录检查：demo_user + 管理员能力）──────────── 登录失败 → 后续全部跳过
  │
  ├─ TC-01（创建7章智能体）→ TC-02（生成7章报告）→ TC-03（质检评分重写）
  │   TC-02依赖TC-01              TC-03依赖TC-02
  │
  ├─ TC-01b（创建2章智能体）→ TC-02b（生成2章报告）
  │   TC-02b依赖TC-01b              精简版，快速验证
  │
  ├─ TC-04（EDD报告）→ TC-05（质检评分重写）
  │   TC-05依赖TC-04
  │
  ├─ TC-01b → TC-07（用户侧生成信贷报告）→ TC-08（用户侧质检/评分/重写）
  │   TC-07依赖TC-01b              TC-08依赖TC-07
  │
  ├─ TC-05b（独立质检评分重写）← 默认对本轮回归会话，E2E_SESSION_KEYWORD 可指定
  │
  ├─ TC-80（模型对比，modelcompare 套件）
  │
  └─ TC-06（环境清理）← 按回归编号/登记标题只删本轮数据，每次执行自动静默运行
```

> **回归编号与安全清理（重要）**：每轮自动化启动时生成回归编号（`E2E+月日时分`，run.py 自动注入，日志可见）。
> 本轮创建的智能体命名、生成指令、登记的会话标题全部携带/关联编号；TC-06 **只删除带本轮编号的智能体和登记标题的会话**——
> 其他人或历史生成的数据一律不动。会话标题与 sessionId 登记在 `e2e_state/sessions_<编号>.txt`（平台会重命名会话标题，以登记为准）。
> 需要清理某轮历史残留时：`$env:E2E_RUN_TAG="E2E10131903"; python run.py clean`。
> **命名规范**：测试新增的任何资源（智能体/未来的 skill/知识库等）命名一律带 `-E2E+时间戳` 后缀（`flows.CREDIT_AGENT_LITE` 同款）；
> 会话标题由平台按主题重命名、后缀留不住，以 `flows.remember_session()` 登记的实际标题+sessionId 为准。
> **清理时序**：智能体的删除一律放在**全部评分/核对完成之后**——智能体一旦删除，其会话会丢失三栏式工作区视图（评分面板不可用），
> 这是实测确认的平台行为。

### Marker 体系

| marker | 说明 |
|---|---|
| `user_side` | 用户侧账号用例 |
| `admin` | admin 账号用例 |
| `e2e` | 真实在线生成，慢，需凭证 |

## 生成报告

```bash
python gen_report.py
start 测试报告.html
```

报告内容：
- 按账号分组、**每个步骤的执行结果（✅/❌）+ 耗时**
- **步骤失败/不符预期**：自动附"失败截图"+"页面文本 log"
- **校验步骤**：`check_step` 显示预期/实际，不符附截图
- 报告正文可折叠展开、每步耗时、用例时间戳
- 目标环境地址从 `E2E_BASE` 环境变量动态读取
- 纯静态 HTML，自带截图与正文，可独立分享

## 技术栈与框架架构

| 组件 | 作用 | 文件 |
|---|---|---|
| Playwright | 浏览器自动化（Chromium headless） | `conftest.py` fixture |
| pytest | 测试框架 + marker 分级 + parametrize | `pyproject.toml` |
| allure-pytest | 结果采集（步骤/截图/附件） | `--alluredir` |
| flows.py | 共享流程 + `do_step`/`check_step` 逐步记录 | 失败自动附截图+log |
| login_state.py | 登录状态共享 | TC-00 设置，fixture 读取决定跳过 |
| gen_report.py | 自研中文 HTML 报告生成器 | allure JSON → 静态 HTML |
| run.py | 执行入口：交互选环境+勾选+依赖检查+拓扑排序+自动清理 | `python run.py <编号\|all>` |

## 常见问题

**Q: 中文文件名乱码？** A: 命令前加 `. .\utf8.ps1;`
**Q: 切换目标环境？** A: `$env:E2E_BASE="http://xxx"; python run.py all` 或交互式选[2]自定义
**Q: 报告生成超时？** A: 设 `$env:E2E_REPORT_TIMEOUT=1200`
**Q: 登录失败后用例全跳过？** A: 正常行为，TC-00登录检查失败会设置 `login_state.LOGIN_OK=False`，后续fixture自动 `pytest.skip()`
**Q: 选中用例有依赖未选？** A: 脚本提示补选，确认后自动按依赖顺序（拓扑排序）执行
**Q: 每次执行都自动清理？** A: 是，`run()` 自动静默执行TC-06——**按回归编号只删本轮数据**，仅提示"环境已清理完成"。`python run.py clean` 可单独清理
**Q: 回归编号是什么？** A: 每轮自动化的唯一标记（`E2E+月日时分`，日志头部可见）。测试创建的智能体/会话全部携带，清理按它精确删除；想清某轮历史残留：`$env:E2E_RUN_TAG="该轮编号"; python run.py clean`
**Q: 为什么用 demo_user 账号？** A: 2026-10-13 起自动化统一使用 demo_user（具备管理员权限），admin/员工甲 不再被自动化登录或清理，避免影响他人在用账号
**Q: 为什么代码里没有真实企业名/工单号/IP？** A: 脱敏约定——本仓代码与文档零真实值，全部为占位符；真实值经环境变量注入（E2E_COMPANY / E2E_TICKET_NO / E2E_USERNAME 等），数据与报告目录不入库
**Q: 独立测试质检评分？** A: `python -m pytest tests/test_05b_qc_standalone.py -v`，默认对本轮回归会话；可用 `$env:E2E_SESSION_KEYWORD="关键词"` 指定（精确匹配，找不到会跳过）
**Q: UI 选择器失效？** A: 平台前端升级后选择器可能漂移，重点调 `tests/flows.py` 中的 `placeholder/has_text` 选择器
