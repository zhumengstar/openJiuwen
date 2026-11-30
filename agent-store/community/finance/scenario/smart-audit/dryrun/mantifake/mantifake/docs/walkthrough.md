# MultiFake — Phase 1 完成总结

## 已完成

### 检测器部署
两个检测测器已完整部署并通过端到端验证：

| 检测器 | 论文 |
|--------|------|
| **CNNDetection** | CVPR 2020 |
| **UniversalFakeDetect** | CVPR 2023 |

> 模型权重文件大小与推理耗时取决于运行环境，请以本地实测为准，勿作为基线硬编码。

### 推理验证结果

| 图片 | CNNDetection | UniversalFakeDetect |
|------|-------------|-------------------|
| 真实样本 | ✅ real | ✅ Real |
| AI 生成样本 | ✅ Fake | ✅ Fake |

### 架构

```
multifake/
├── detectors/
│   ├── cnn_detection/           # CNNDetection (git clone)
│   └── universal_fake_detect/   # UniversalFakeDetect (git clone)
├── server/
│   ├── app.py                   # Flask API (端口 8080)
│   └── adapters/                # 统一适配器层
│       ├── base.py              # BaseDetector 抽象类
│       ├── cnn_adapter.py       # importlib 精确导入
│       └── universal_adapter.py # 临时 sys.path 注入
├── web/
│   └── index.html               # 暗色主题单页应用
├── test_images/                  # 测试图片集
├── uploads/                      # 用户上传
└── results/                      # 检测结果 JSON
```

### 关键技术决策

1. **模块隔离**：CNNDetection 用 `importlib` 精确导入，避免 `networks` 模块名冲突；UniversalFakeDetect 用临时 `sys.path` 注入后清理
2. **懒加载**：模型在首次调用 `detect()` 时才加载，加速启动
3. **端口 8080**：避免 macOS AirPlay 占用 5000

## 启动方式

```bash
cd __PROJECT_ROOT__
source .venv/bin/activate
cd server && python app.py
```

浏览器访问 → http://<服务地址>:<端口>  # 默认 localhost:8080，以部署时 APP_HOST/APP_PORT 配置为准

## 下一步
- 收集更多测试图片（AI_GEN_TOOL_X1 / AI_GEN_TOOL_X6 / AI_GEN_TOOL_X2 / 真实照片）
- Phase 2: 部署 AIDE (ICLR 2025) 和 DIRE (ICCV 2023)
