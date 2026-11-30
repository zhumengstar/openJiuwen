# 设计器视频生成 Demo（端到端）

```text
用户提示词
  -> 导演链（DesignerDirectorChain）
       剧本分析：story / style_lock / characters / scenes / clips
       Brief 创作 + 审阅
       StoryBoard（分镜表）+ 审阅
  -> 建图（SmartGraphBuilder）
       n_brief(text) -> n_storyboard(table)
       n_character_*(image) / n_scene_*(image)   ← 角色图、场景图
       n_clip_*(video)                            ← 每个分镜一段视频（带角色/场景参考图）
       n_compose(video)                           ← ffmpeg 拼接最终成片
  -> 执行（DesignerRunCoordinator + DesignerGraphRunner）
       节点按 DAG 顺序执行，媒体统一走 DesignerMediaPort（MiniMax image-01 / MiniMax-H3）
  -> 产物落盘 + 打印最终成片路径
```

图片、视频生成都通过核心的 `Model.generateImage` / `Model.generateVideo` 统一出口完成
（`MiniMaxMediaPort` 用任务流 kwargs 表达 MiniMax 协议），最终 compose 由 ffmpeg 拼接。

## 1. 先安装 core + designer 到本地仓库

```bash
cd /path/to/agent-core-java
mvn -pl designer -am install -DskipTests
```

## 2. 准备 ffmpeg

最终成片由 ffmpeg 拼接：

```bash
ffmpeg -version            # 已在 PATH 中即可
# 或显式指定
export FFMPEG_BIN=/path/to/ffmpeg
```

## 3. 填写两份配置文件

模型连接信息写在 `src/main/resources` 下的两份 JSON 里（读取方式与 `examples/multi-modal-inference`
的 `ExampleApiConfigLoader` 一致：先 `-D` 指定路径，再环境变量，最后 classpath 资源）：

**`llm-apiconfig.json`** —— 导演链对话模型：

| 键 | 必填 | 说明 |
|---|---|---|
| `API_BASE` | 是 | OpenAI 兼容地址，如 `https://api.deepseek.com/v1` |
| `API_KEY` | 是 | 对话模型 key |
| `MODEL_NAME` | 是 | 对话模型名，如 `DeepSeek-V3` |
| `MODEL_PROVIDER` | 否 | 默认 `OpenAI` |
| `LLM_SSL_VERIFY` | 否 | 默认 `True` |

**`video-apiconfig.json`** —— 生图/生视频（MiniMax）：

| 键 | 必填 | 说明 |
|---|---|---|
| `API_BASE` | 是 | MiniMax 区域根，如 `https://api.minimax.cn`（**不要带 `/v1`**） |
| `API_KEY` | 是 | MiniMax key |
| `MODEL_NAME` | 否 | 生视频模型，默认 `MiniMax-H3` |
| `IMAGE_MODEL_NAME` | 否 | 生图模型，默认 `image-01` |
| `MODEL_PROVIDER` | 否 | 默认 `OpenAI`（MiniMax 走 OpenAI 兼容客户端） |
| `LLM_SSL_VERIFY` | 否 | 默认 `True` |

覆盖配置文件路径（无需改动 classpath 里的文件）：

```bash
mvn -q compile exec:java \
  -Dopenjiuwen.example.llm.config=/abs/llm.json \
  -Dopenjiuwen.example.video.config=/abs/video.json
# 或环境变量 OPENJIUWEN_LLM_API_CONFIG / OPENJIUWEN_VIDEO_API_CONFIG
```

其它可选环境变量：

| 变量 | 说明 |
|---|---|
| `VIDEO_DEMO_WORK_DIR` | graph/run 文档目录，默认为模块下 `data` |
| `VIDEO_DEMO_OUTPUT_DIR` | 生成产物目录，默认为模块下 `outputs` |
| `VIDEO_DEMO_MAX_WAIT_MINUTES` | 最长等待，默认 45 分钟 |
| `VIDEO_DEMO_MAX_CLIPS` | 冒烟模式：只生成前 N 个分镜（默认不限制） |
| `VIDEO_DEMO_DIRECTOR_STAGES` | 导演链档位，默认 `minimal`（见下表） |
| `VIDEO_DEMO_PROMPT` | 默认提示词，可被命令行参数覆盖 |

导演链档位（只影响对话模型的请求次数，不影响图片/视频生成）：

| 档位 | LLM 请求 | 流程 | 适用 |
|---|---|---|---|
| `minimal`（默认） | **1 次** + 最多 1 次计划修复 | 单次调用同时产出 brief + 角色/场景/分镜 | 最省调用，适合快速出片 |
| `lean` | **2 次** + 最多 1 次计划修复 | 剧本分析 + brief；分镜直接取分析结果 | 平衡 |
| `full` | **5 次** + 最多 1 次计划修复 | 分析、brief、brief 审阅、storyboard、storyboard 审阅 | 最完整，画质控制最强 |

计划修复只在“声明了角色但没有任何镜头引用它 / 某镜头 on_screen 为空 / 某镜头 timeline 低于 4 秒”时触发。

**镜头数量与单镜时长会跟随提示词**：例如提示词里写“视频是 2 个镜头，每个镜头 4 秒，总共 8 秒”，
导演链会解析出 `2 个 clip × 4 秒`，在系统提示里明确“恰好 2 个镜头、每个 4 秒”，并在计划生成后
按 4 秒重写 timeline（`0-4s`、`4-8s`）；多出来的镜头会被裁掉。未指定时沿用默认：3~6 个镜头、每个 5 秒。
支持的写法：`2个镜头 / 两个分镜 / 2 shots / 4 clips`、`每个镜头4秒 / 4秒一个镜头 / each shot 4 seconds`、
`总共8秒 / total 8 seconds`。

## 4. 运行

```bash
cd examples/designer-video-generate
mvn -q compile exec:java
# 或指定提示词
mvn -q compile exec:java -Dexec.args="雪山日出，一只白狐跃过冰面，电影感，8 秒"
```

## 产物

```text
designer-video-generate/
  logs/
    run-YYYYmmdd-HHmmss.log      # 每次运行的完整控制台日志（含进度、错误、节点状态）
  data/
    graphs/*.json                # graph 文档（DesignerGraphStore）
    runs/*.json                  # run 文档
  outputs/
    designer_brief_*.md          # Brief
    designer_storyboard_*.md     # 分镜表
    designer_character_*.png     # 角色图
    designer_scene_*.png         # 场景图
    designer_clip_*.mp4          # 分镜视频（含 *_lastframe.jpg 尾帧）
    designer_compose_*.mp4       # 最终成片
```

控制台会打印导演链解析出的角色/场景/分镜、每个节点的状态流转，以及最后每个节点的产物路径和**最终成片路径**；同样的内容会写入本次运行的 `logs/run-*.log`。

## 退出码

| 码 | 含义 |
|---|---|
| 0 | 全部节点完成，成片已生成 |
| 1 | 执行失败或超时（节点错误见控制台） |
| 2 | 两份 apiconfig.json 缺少必填键（控制台会列出缺哪几个） |

## 注意

- **会真实调用模型并产生费用**：一次完整演示通常包含 2~3 张角色图、1~2 张场景图、3~6 段分镜视频，分镜视频单段可能耗时 1~3 分钟。
- **对话模型要求**：需能按 JSON 输出剧本结构（导演链提示词已内置 schema），不支持 JSON 输出的模型会退化为默认最小剧本。
- **MiniMax 区域**：base 用区域根（`api.minimax.cn` / `api.minimax.io` / `api.minimaxi.com`），端口类错误或 401 会按区域自动回退。
- 工作目录可复用：重跑会生成新的 graph/run，旧产物不会被删除。
