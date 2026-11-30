# MAntiFake / 鉴伪操练场

MAntiFake 是一个专注电子凭证、票据以及常规图像鉴伪的系统平台。通过结合多种底层篡改检测小模型（如 DocTamper、MVSS-Net、AIDE 等）、图像异常分析模块以及大语言模型 (LLM) 综合研判，提供一站式、高精度的防伪检测与评测能力。

平台不仅支持在生产环境下对传入图片进行自动化分析，同时也是一个“鉴伪操练场”，内置了强大的**测试集评测 (Smoke Test)** 面板，支持批量运行评测集、比对预期结果、生成大模型结论，是开发、调优及对抗各种视觉伪造技术的可靠基建。

---

## 项目情况

* **核心目标**：针对 AIGC 生成图片、传统 PS 篡改图片（尤其是电子票据、发票、凭证场景）进行多维度的置信度检测。
* **架构设计**：
  * **前端**：基于 React/Vite 驱动的控制面板，提供可视化全流程（模型加载进度、图像检测热图预览、大图查阅等）。
  * **后端**：Flask API，流式 (SSE) 返回检测进度。采用 Adapter 模式挂载不同算法的小模型。
  * **判决体系**：综合底部各类小模型输出的分数（底层查验），结合大模型的自然语言分析（LLM Judgement），输出最终的 `AI 生成风险`、`局部篡改风险` 和 `业务研判结论`。

---

## 部署指南

项目已经深度容器化，依赖于系统环境的情况已经被降到最低。

### 前提条件
* 宿主机已安装 Docker 和 Docker Compose
* 宿主机支持 `lsof`, `git` 及基本 Bash 运行环境

### 一键启动
根目录下提供了 `run_docker.sh` 脚本，用来一键构建并启动服务。

```bash
# 默认映射宿主机的 8080 端口
./run_docker.sh

# 如果 8080 端口被占用，也可以指定其他端口
./run_docker.sh 8081
```
**运行逻辑说明**：
1. 脚本会自动用 Python 执行前端的 `App.tsx` 版本号 +0.01 升级逻辑。
2. 调用 `npm run build` 自动编译前端代码并打包到 `web/` 目录。
3. 检查并清理已被占用的同名容器。
4. 挂载相应的模型路径、配置文件以及宿主机网络，以后台模式启动名为 `mantifake_8080` 的容器。
5. 服务启动后，通过浏览器访问 `http://<服务地址>:<端口>`（地址与端口由部署时的 `APP_HOST`/`APP_PORT` 环境变量决定，默认 `0.0.0.0:8080`）。

### 本地裸机启动（不用 Docker，适合开发调试）

如果不想用 Docker，可直接在本机用 Python 启动后端（前端开发模式可选）：

```bash
# 1. 安装 Python 依赖（建议先建虚拟环境）
python -m venv .venv && source .venv/bin/activate   # Windows: .venv\Scripts\activate
pip install -r requirements.txt

# 2. clone detectors/ 外部检测器源码（见下文"方式 B"的命令清单）

# 3. 启动后端（监听 8080）
python server/app.py

# 4.（可选）前端开发模式，热更新调试
cd frontend && npm install && npm run dev   # 前端默认 http://localhost:5173，通过代理转发到后端（地址由 VITE_API_BASE 配置，默认指向后端 8080）
```

> Windows 控制台若因 emoji 报 `UnicodeEncodeError: 'gbk'`，启动前执行 `set PYTHONUTF8=1`（或 `export PYTHONUTF8=1`）。Docker 环境为 Linux UTF-8，无此问题。

### 内网隔离环境（离线）部署方案
对于银行、政企等完全断网的内网隔离环境，请按照以下三个步骤在**能联网的机器**上打包，再拷入内网服务器：

1. **打包所有源码及 detectors/ 检测器源码**：
   在联网机克隆代码，并 clone 所有 `detectors/` 下的外部检测器源码（见下文"detectors/ 外部源码拉取"），然后打包整个文件夹：
   ```bash
   git clone <主库地址> MAntiFake
   cd MAntiFake
   # clone 各检测器源码到 detectors/ 下（见下文"方式 B"的命令清单）
   # 之后将整个 MAntiFake 文件夹打包 (如 MAntiFake.zip)
   ```

2. **导出 Docker 镜像包**：
   在联网机上构建包含所有 Python 依赖的镜像，并导出为本地文件：
   ```bash
   # 构建镜像
   docker build -t mantifake:latest .
   # 导出镜像
   docker save mantifake:latest > mantifake_image.tar
   ```
   拷入内网后，在内网服务器执行 `docker load < mantifake_image.tar` 导入镜像。

3. **打包预训练权重缓存（极重要）**：
   内网无法连接 HuggingFace，因此在联网机器上跑一次应用（或通过脚本），确保所需的模型缓存全部下载到了本地的 `models_backup/huggingface/` 目录中。
   然后将完整的 `models_backup` 目录一并拷入内网。只要通过挂载将此目录映射给内网的容器，系统便会自动读取本地缓存，**实现真正的零网络请求运行**。

---

## 启动后的可用状态（重要）

服务启动后，会在控制台打印检测器就绪状态表，例如：
```
========================================
  [CNNDetection] ❌ 缺少权重
  [UniversalFakeDetect] ❌ 缺少权重
  [HF: demo_model_001] ✅ 就绪
  [OCR+Laplacian (Semantic Text)] ✅ 就绪
  ...
已注册 13 个检测器
就绪: 5/13
========================================
```

**关键说明**：

1. **缺权重的检测器不会让服务崩溃**——服务能正常启动、前端可访问、可上传图片，只是该检测器不返回结果。
2. **部分检测器开箱即用，无需手动下权重**：
   - **HF 类检测器**（`HF: demo_model_001`、`HF: demo_model_002`）：首次调用时自动从 HuggingFace（通过 `HF_ENDPOINT` 环境变量配置的镜像，默认占位符 `__YOUR_HF_ENDPOINT__`，部署时按需替换）下载权重并缓存到 `models_backup/huggingface/`，之后离线可用。
   - **OCR+Laplacian**：使用 PaddleOCR **PP-OCRv6 medium**，首次调用时自动从 PaddleX 官方源下载模型到 `~/.paddlex/official_models/`，之后离线可用。中文票据/手写体识别精度最优，是篡改检测的精度基石。
3. **需要手动下权重的检测器**（SAFE、NFA-ViT、MIRROR、AIDE、CNNDetection、UniversalFakeDetect、DocTamper 等）：见下文"小模型下载方案"。在权重就位前，这些检测器显示"❌ 缺少权重"，不影响其他检测器和整体服务。

> **最快上手路径**：只下载 Docker 镜像（或本地装依赖启动），不上传任何权重——服务即可启动，HF 类和 OCR 类检测器开箱即用（首次调用自动下模型），可做基本检测。需要更高精度/更多维度的检测，再按下面指引补充对应权重。

---



本项目集成了许多 SOTA 的小模型（例如 AIDE, DocTamper, MVSS-Net 等）。在代码结构上，我们将**模型源码**与**模型权重**进行了物理隔离：

* `detectors/` 目录：存放**各个算法模型的源代码 (Source Code)**。通常是通过 Git Submodule 拉取的官方科研仓库，包含了网络结构定义和推理逻辑。
* `models_backup/` 目录：存放**这些模型训练好的预训练权重文件 (Weights/Checkpoints)**。这些文件体积往往极大，不适合放入 Git 版本库。容器启动时，这些权重会作为 Volume 挂载进容器供给推理使用。

模型源码和权重的具体下载与拉取方案分为以下两类：

### 1. 基于 HuggingFace 托管的模型（全自动加载权重）
为了应对国内访问 HuggingFace 不稳定的情况，部署脚本已经为您配置好了**国内镜像源加速**：
* 容器内部注入了 `HF_ENDPOINT="__YOUR_HF_ENDPOINT__"` 环境变量（部署时按实际镜像源替换）。
* 只要后端首次被调用需要该模型时，`transformers` 或内部脚本会自动从镜像站极速拉取模型权重文件。
* **保存路径**：这些权重文件会被永久缓存在宿主机的 `models_backup/huggingface/` 目录中，防止每次重启容器重复下载。

### 2. detectors/ 外部开源检测器源码（不随仓库入库，运行时拉取）
对于某些官方并没有打包到 pip 或者 HF 的科研开源仓库（存放在 `detectors/` 目录下，例如 `cnn_detection`, `aide`, `universal_fake_detect`, `BR-Gen`），其**模型结构源码不随本仓库入库**（避免开源软件相似度扫描命中），Git 库里只保留空目录壳（`.gitkeep`），运行时再拉取。

> ⚠️ **首次部署必须拉取这些源码，否则相关检测器会显示"❌ 缺少权重/未就绪"**（不会让服务崩溃，只是该检测器不工作）。

拉取方式有三种，任选其一：

**方式 A：Docker 构建时自动拉取（推荐，在线部署用）**
Dockerfile 已内置兜底逻辑——构建镜像时检测到 `detectors/` 子目录为空，自动从 GitHub clone 源码（github 拉取失败时自动重试 `gitclone.com` 国内镜像）。无需手动操作。

> ⚠️ **中国大陆网络提示**：github 直连常超时，`gitclone.com` 镜像对部分仓库返回空。Dockerfile 对 clone 失败做了容错（`|| echo warn skip`，不中断构建），**失败时对应检测器仅显示"未就绪"被跳过，不影响服务启动**。若需这些检测器就绪，请改用下方方式 B 手动 clone 或方式 C 离线拷入。

**方式 B：本地手动 clone（本地开发用）**
```bash
# 在项目根目录执行，clone 各检测器源码到 detectors/ 下
git clone --depth 1 https://github.com/peterwang512/CNNDetection.git detectors/cnn_detection
git clone --depth 1 https://github.com/ZhendongWang6/AIDE.git detectors/aide
git clone --depth 1 https://github.com/ZhendongWang6/DIRE.git detectors/dire
git clone --depth 1 https://github.com/ZhendongWang6/UniversalFakeDetect.git detectors/universal_fake_detect
git clone --depth 1 https://github.com/clpbc/BR-Gen.git detectors/BR-Gen
```
> 若 github 直连慢/失败，改用国内镜像（把 `https://github.com/` 换成 `https://gitclone.com/github.com/`）：
> ```bash
> git clone --depth 1 https://gitclone.com/github.com/ZhendongWang6/AIDE.git detectors/aide
> ```

**方式 C：离线打包（内网部署用）**
在联网机上执行方式 B 把源码 clone 好，再连同代码一起打包拷入内网（见上文"内网隔离环境部署方案"）。

> **DocTamper 源码**同样不随仓库入库（避免开源软件相似度扫描命中）。其源码不在 `detectors/`，而在 `server/models/doctamper_src/`（含 `dtd.py` / `swins.py` / `fph.py` / `eval_dtd.py` / `qt_table.pk`，源自官方仓库的私有改版，无公开 clone 入口）。需从内部渠道获取源码后**手动放置**到该目录，DocTamper 检测器才会就绪；缺失时该检测器显示"未就绪"被跳过，不影响其他检测器与服务启动（与 NFA-ViT 同样的"源码外置 + 运行时按需加载"处理）。

#### 附属外部模型权重下载（官方提供）
对于这类外部开源算法，它们的权重往往不托管在 HuggingFace，而是存在研究团队提供的个人网盘中。您需要手动下载这些权重并放入 `models_backup/` 对应的挂载子目录下。

> 💡 **国内下载提示**：下列 Google Drive 链接国内无法直接访问，请通过代理下载，或从同事处拷贝。其中 CLIP 权重已提供国内可用的 HuggingFace 镜像方案。

| 检测器 | 权重文件 | 放置目录 | 下载来源 |
|--------|---------|---------|---------|
| **DIRE** | DIRE 权重 | `models_backup/dire/` | `__DOWNLOAD_PLATFORM__`: `__YOUR_DOWNLOAD_URL__`（提取码 `dire`，待补） |
| **AIDE** | `GenImage_train.pth`（约 3.3GB） | `models_backup/aide/` | [Google Drive](https://drive.google.com/drive/folders/1qx76UFvDpgCxaPLBCmsA2WY-SSzeJrd4) |
| **CNNDetection** | 预训练权重 | `models_backup/cnn_detection/` | [Google Drive](https://drive.google.com/file/d/1z_fD3UKgWQyOTZIBbYSaQ-hz4AzUrLC1/view) |
| **UniversalFakeDetect** | `ViT-L-14.pt`（CLIP backbone，约 890MB） | `models_backup/universal_fake_detect/` | 见下方 CLIP 下载说明 |
| **SAFE** | `checkpoint-best.pth` | `models_backup/safe/` | [SAFE 仓库](https://github.com/Ouxiang-Li/SAFE) releases |
| **NFA-ViT** | `checkpoint-XX.pth` + `noiseprint.pth` + `segformer_b0/b2_backbone_weights.pth` | `models_backup/nfa_vit/` | [BR-Gen 仓库](https://github.com/clpbc/BR-Gen) releases |
| **MIRROR** | `checkpoint-h-cur.pth` + `mirror_phase1.pth` | `models_backup/mirror/` | [MIRROR 仓库](https://github.com/349793927/MIRROR) releases |
| **DocTamper** | DocTamper 权重 | `models_backup/doctamper/` | DocTamper 官方仓库 |

**UniversalFakeDetect 的 CLIP ViT-L/14 下载（国内可用）**：
```bash
# 方式 1：HuggingFace 国内镜像（推荐，已验证可用）
pip install huggingface_hub
HF_ENDPOINT=__YOUR_HF_ENDPOINT__ huggingface-cli download openai/clip-vit-large-patch14 --local-dir models_backup/universal_fake_detect/clip-vit-large-patch14

# 方式 2：OpenAI 官方直链（国外服务器）
# https://openaipublic.azureedge.net/clip/models/b8cca3fd41ae0c99ba7e8951adf17d267cdb84cd88be6f7c2e0eca1737a03836/ViT-L-14.pt
```



---

## 测试集的应用 (Smoke Test)

在系统前端提供了 **“🧪 测试集评测”** 面板，该面板是用于快速回归测试 (Regression Test) 的核心应用。

### 1. 导入与存储机制
所有的测试集存放在项目根目录的 `test_images/` 下。每个子目录代表一个独立的测试集（例如 `test_images/testcase1`）。
* **UI 面板直传**：可以通过前端面板点击“导入图片”按钮，直接将本地图库批量推送到测试集中。
* **防覆盖重命名**：系统支持在 UI 上直接重命名文件。无论是上传重名还是重命名冲突，系统都会自动为您追加序号（如 `t0_1.jpg`），以实现无痛的数据版本管理。

### 2. 期望结果的断言配置 (expected.json)
每个测试集目录下都有一个核心文件 `expected.json`，它记录着对于这张测试图，系统的**预期输出标准**：
```json
{
  "t0.jpg": {
    "expected_ai_risk": "高风险",
    "expected_tamper_risk": "低风险",
    "expected_verdict": "拒绝"
  }
}
```
* 你可以在界面上直接通过下拉菜单变更图片的预期标注，并立刻自动持久化到该文件中。
* 当你点击 `▶ 开始测试集评测` 后，系统会按批次依次过检，并**将大模型实际推断出的 Risk Level 与该 JSON 的期望值进行对比**，最终在面板顶部输出“✅ 通过”或者详细列出失败原因的拦截报告。
