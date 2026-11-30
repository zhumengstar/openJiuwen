# ut — 智能陪练纯单元测试

无 LLM、无 HTTP。测试 web_app.py 中可独立测试的纯函数逻辑。

由于源码函数嵌入在 Flask 路由中（未独立抽取），每个测试文件包含镜像源码逻辑的辅助函数，
再对这些辅助函数进行测试。

## 测试模块清单

| 文件 | 模块 | 源码位置 | 测试内容 |
|------|------|----------|----------|
| `test_customer_profile.py` | 客户画像模块 | web_app.py 行 1338-1452, 848 | 客户对象校验、conversation_id 安全校验、存在性校验 |
| `test_chat_history.py` | 聊天记录模块 | web_app.py 行 1005-1044 | 文件名生成（ongoing/finished）、数据格式化与过滤 |
| `test_knowledge_file.py` | 知识文件模块 | web_app.py 行 1807-1868, 181-210 | 扩展名移除、特殊字符清理、路径安全校验 |
| `test_config_management.py` | 配置管理模块 | web_app.py 行 100-178 | apiKey 提取与跳过、IAM 字段提取与键名前缀 |
| `test_file_upload.py` | 文件上传模块 | web_app.py 行 473-509 | 文件缺失/空文件名拒绝、默认值与自定义值 |
| `test_chat_analysis.py` | 聊天分析保存模块 | web_app.py 行 212-260 | 字段提取、默认 stage、已有数据追加保留 |
| `test_flywheel.py` | 飞轮保存模块 | web_app.py 行 1638-1701 | 字段提取、记录构建、goodcase/badcase 校验、记录追加 |

## 运行方式

```powershell
pip install -r requirements-dev.txt
pytest . -v
```
