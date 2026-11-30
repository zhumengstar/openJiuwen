# 首页设计规范 E2E 测试

> 首页设计规范端到端测试，覆盖页面结构 / 四大能力内容 / 响应式布局 / 交互效果 / 性能加载。

## 🎯 快速开始

```bash
# 1. 查看测试信息
bash scripts/verify-homepage-e2e-tests.sh

# 2. 运行所有测试
npx playwright test e2e/homepage-design-spec.spec.ts

# 3. UI 模式调试
npx playwright test e2e/homepage-design-spec.spec.ts --ui

# 4. 生成报告
npx playwright test e2e/homepage-design-spec.spec.ts --reporter=html
npx playwright show-report
```

## 📊 测试概览

- **测试文件**: `e2e/homepage-design-spec.spec.ts`
- **测试用例**: 23 个
- **测试组**: 6 个
- **代码行数**: 378 行

## ✅ 测试覆盖

### 1. 页面结构测试 (7 个)
- 标题区显示
- 四大能力卡片
- 核心数据显示
- 场景描述
- 技术标签
- 工作台卡片区
- 悬停效果

### 2. 四大能力内容验证 (4 个)
- 录审一体: 打回归零 + 上传即校验/当场补件 + 多模态大模型
- 智能解析: 99%+ + 字段高亮/秒级定位 + 多模态大模型
- 智能审核: 6倍 + 规则覆盖全/减少遗漏 + 推理大模型
- 规则提取: 小时级 + 政策秒变规则/合规不等待 + 推理大模型

### 3. 响应式布局测试 (3 个)
- 桌面端 (1440px): 四卡横排
- 平板端 (768px): 两卡换行
- 移动端 (375px): 单列堆叠

### 4. 交互效果测试 (2 个)
- 能力卡片悬停效果
- 工作台卡片悬停效果

### 5. 页面结构完整性 (3 个)
- 区域渲染顺序
- 文本内容完整性
- 图标渲染验证

### 6. 性能和加载测试 (2 个)
- 快速加载 (< 5 秒)
- 网络空闲状态

## 🎯 关键验证点

### 技术标签数量
- ✅ 2 个"多模态大模型"（录审一体 + 智能解析）
- ✅ 2 个"推理大模型"（智能审核 + 规则提取）

### 响应式断点
- ✅ 桌面: 1440px (4 列横排)
- ✅ 平板: 768px (2 列换行)
- ✅ 移动: 375px (1 列堆叠)

### 性能指标
- ✅ 页面加载 < 5 秒
- ✅ 网络空闲状态正常

## 📚 文档

- **测试用例矩阵**: 见根目录 `TEST_CASES.md`
- **验证报告**: 见根目录 `VERIFICATION_REPORT.md`
- **E2E 总览**: 见根目录 `E2E_README.md`

## 🚀 运行特定测试组

```bash
# 响应式布局测试
npx playwright test e2e/homepage-design-spec.spec.ts --grep "响应式布局"

# 四大能力内容测试
npx playwright test e2e/homepage-design-spec.spec.ts --grep "四大能力"

# 交互效果测试
npx playwright test e2e/homepage-design-spec.spec.ts --grep "交互效果"

# 性能测试
npx playwright test e2e/homepage-design-spec.spec.ts --grep "性能和加载"
```

## 💡 提示

- 使用 `--ui` 模式可视化调试
- 使用 `--headed` 查看浏览器执行过程
- 使用 `--slow-mo=500` 慢速观察测试步骤
- 使用 `--debug` 进入调试模式

---

**创建时间**: 2026-01-28 | **测试框架**: Playwright | **状态**: ✅ 完成
