# agent-core-ext-multimodal-tools

FEAT-032 工具侧增量（solution 仓，单模块承载全部工具）：

- **图片观察与处理**：`image_observe`（批量观察）、`image_crop`/`image_rotate`/`image_resize`、`desktop_screenshot` 及共用图片资产服务层；
- **办公文档一期最小集（Java 轨道，L2 §4.5.1）**：`document_inspect`/`document_read`/`document_search`/`document_edit_text`/`sheet_edit`/`pdf_edit`，覆盖 Word/Excel/PDF/PPT/WPS 五格式族的读取、基础编辑、保存。

## 图片工具面

| 工具 | 能力 | 关键语义 |
| --- | --- | --- |
| `image_observe` | 单图/多图观察，返回给当前模型 | 每项 source 必填，description/region/rotation/clarity/min_side 可选；受控并行、**完成顺序不影响输出顺序**；单项失败不取消其他项，全部失败才整体失败；单批最多 20 张，超限显式失败**不自动拆批**；clarity 缺省 default（封顶 2048、只缩不放）；带 region 的项按 min_side 放大保底 |
| `image_crop` | 按像素区域裁剪 | region 左上原点；越界显式失败（CONTENT_INVALID），不做静默截断；min_side 缺省 512、传 0 关闭，裁剪后最长边不足则等比放大并标 interpolated/effectiveScale |
| `image_rotate` | 顺时针旋转，画布外接扩展 | 负角度归一化到 [0,360)；缺省 0 |
| `image_resize` | 等比缩放 | width/height/longest_edge/scale/clarity 五选一；clarity 预设只缩不放 |
| `desktop_screenshot` | 本地桌面截图 | 每连接串行；connectionId/machineId/capturedAt/屏幕信息；headless 显式 ENVIRONMENT_UNAVAILABLE |

图片服务层不变量：原图不可变、版本=内容摘要；链式调用合成变换链后**从原图一次重编码**（无二次有损压缩）；缓存键=原图版本+参数链+编码参数；`transform.scaleX/scaleY` 坐标映射留存；EXIF 方向加载即归一。

min_side 放大保底：算子顺序 crop -> rotate -> min_side 保底 -> clarity 封顶；放大后 clarity 封顶取 max(预设最长边, min_side)，避免刚放大又被缩回。放大结果如实标注为插值（interpolated=true + effectiveScale=min_side/croppedLongestSide），**不加锐化、不声称恢复细节**；min_side 进入缓存键，不同保底不共用派生资产。保底复用既有 Resize(LONGEST_EDGE) 算子（isDownscaleOnly=false），零新增图像代码与依赖。

## 文档工具面（一期最小集）

| 工具 | 能力 | 关键语义 |
| --- | --- | --- |
| `document_inspect` | 探查 | 格式（魔数判定）、大小、SHA-256 版本、结构（sheets/段落数/页数或不可用原因/加密标记）、一期支持与不支持操作清单 |
| `document_read` | 范围读取 | docx 段落/表格、xlsx/xls A1 区域与行范围（公式=缓存值+公式文本）、pdf 逐页文本（扫描页标 unrecognizedRanges；**表格提取一期不提供**，请求时在 unsupportedOptions 如实标注）、pptx/ppt 形状文本、doc 段落；readRanges/unreadRanges/truncatedRanges 如实返回 |
| `document_search` | 全文搜索 | 字面查询、位置命中（段落/sheet!A1/页行/幻灯形状）；**全文档扫描，maxResults 只限返回条数不改变 totalHits/complete 事实** |
| `document_edit_text` | 文本替换 | docx（含页眉页脚/脚注尾注）/pptx 走 **zip/XML 直改保真替换**：跨 run 匹配、仅目标文本节点变化、其余 part 字节零改动（逐 part 比对测试锁定）；.ppt 为 HSLF 全文件重写（结果带 saveMode 与丢失边界）；.doc 一期只读显式拒绝；dry_run 预览；matched=0 不产出文件 |
| `sheet_edit` | 表格编辑 | xlsx/xlsm/xls：set_cells（字符串/数字/布尔/=公式）、insert_rows/delete_rows；公式缓存值策略（不重算）；POI 重写保存边界在 facts 中如实返回 |
| `pdf_edit` | 叠加式编辑 | watermark/page_number/extract/merge/fill_form；**正文重排显式拒绝**；加密 PDF 显式 FILE_ENCRYPTED；非 ASCII 叠加文本必须显式 fontPath（TTF） |

文档工具通用语义：原文件不可变；编辑产物是新版本文件（`output_path` 不得已存在，除非 overwrite）；`expected_version` 乐观校验（VERSION_CONFLICT 带 expected/actual）；路径限 workspace 内（防 `..` 穿越）；WPS 原生（.wps/.et/.dps）显式 FORMAT_UNSUPPORTED 并指向二期 LibreOffice 转换轨道；render/query/create 一期显式 OPERATION_UNSUPPORTED，不占位冒充。

## 装配

```java
// 图片观察工具（含桌面截图）
ObservationToolSuite.Registration r1 = ObservationToolSuite.registerOnto(agent);
// 文档工具（一期最小集）
ObservationToolSuite.Registration r2 = ObservationToolSuite.registerDocumentsOnto(agent, workspaceRoot);
r1.uninstall(); r2.uninstall();
```

工具以固定 id（=工具名）替换语义注册进 `Runner.resourceMgr()` + `AbilityManager`；多宿主隔离场景用带 cardId 的构造器。

## 依赖与构建

办公一期 jar 增量实测 **0～1.8MB**（POI 5.5.1/PDFBox 2.0.37 主干在 **agentcore ≥0.1.17** 已支付；唯一条件项是 poi-scratchpad +1.8MB，其传递依赖 commons-math3/commons-codec 在 0.1.17 中已存在）。**基线前提**：已发布的 `agent-core-java-0.1.16.pom` 不含 POI/PDFBox，若宿主停在 0.1.16（solution `common` 根 pom 当前值），本模块会带入 POI 主干 16.4MB＋PDFBox 主干 4.3MB＋commons-math3 2.2MB≈23MB，建议把 common 基线提到 0.1.17。

**tabula 已评估后撤销**（原用于 PDF 表格提取，链重 2.7MB）：它会带入 jts-core 的 EPL-2.0/EDL-1.0 双许可、jai-imageio 两包的 BSD-3＋nuclear 免责条款与 JJ2000 许可，还传递 `slf4j-simple`（与宿主 logback 双 provider）与旧线 `org.bouncycastle:jdk15on:1.69`。撤销后依赖树只剩 Apache-2.0 与一个 BSD-3（curvesapi，随 POI 主干）；PDF 表格提取移交二期脚本轨道（render 转图片后交观察/OCR）。

仍保留的 exclusions：`poi-ooxml` 排除 `org.bouncycastle:*`（不承载 OOXML 加密/签名，加密文档显式报 FILE_ENCRYPTED）；PDFBox 经 dependencyManagement 钉死 2.0.37，禁止任何 3.x 传递（tess4j 因此不引入）。

```bash
mvn -pl common/agent-core-ext-java/agent-core-ext-multimodal-tools test                              # 0.1.16 基线
mvn -pl common/agent-core-ext-java/agent-core-ext-multimodal-tools -Dagent-core-java.version=0.1.17 test
```

## 验收状态（2026-10-14/15/21）

- 图片工具：137 项单测全绿（双基线）；`image_observe` 真实 Agent 闭环 GLM/Qwen/Kimi 三款 PASS；`desktop_screenshot` 真机验收 PASS（证据 `doc/validation-multimodal-tools-20261014/`、`doc/FEAT-032-工具首批验收记录-20261014.md`）。
- 文档工具：保真替换逐 part 字节比对、跨 run/页眉命中、dry_run、版本冲突、静默覆盖拒绝、公式缓存值、扫描页标记、加密显式失败、WPS/CSV 显式拒绝等契约测试全绿。
- 已知缺口：`.doc` 读取路径无 fixture（HWPF 不能从零创建 .doc，待 P0 样例资产库补真实样本）；真机截图在 headless CI 按 assume 跳过；`image_observe` 20 图/大图批量与流式路径未在真实模型复验；min_side 放大保底只有离线单测，未在真实模型复验识图收益。

## 边界与后续

- 独立预处理工具在 FEAT-032 需求中为 OUT；裁剪/旋转/缩放是 solution 增值工具（开发计划 D6）。
- 办公二期（渲染/重算/生成/WPS 转换）走 Skill+Python 脚本轨道（L2 §4.5.2），依赖受控镜像确认（R3）。
- `items[]` 原生工具结果契约待 agentcore BUG-2 合入后切换，服务层不变。
- `DesktopConnector` SPI 已冻结；远程桌面操作（H2）待 L2 第 8 章拍板。
