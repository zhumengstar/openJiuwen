# 多源检索与知识图谱概念机

本目录提供一个以合成数据验证的参考切片：多源内容摄取、关键词和向量混合检索、授权过滤与证据回查、来源策略及回放评测；另附多表知识图谱构建过程的可视化概念机。它是概念验证，不是生产知识图谱平台或已接入客户系统的完整产品。

## 本次范围

- 支持 Markdown 和参考资讯内容的切分、投影、版本发布、关键词／向量检索与 RRF 融合；OpenSearch 是可替换的可选后端。
- 支持参考身份下的来源授权、证据回查、策略编译及回放比较；第三方模型、真实身份源和真实业务系统需由部署方独立接入和验收。
- `examples/concept-ui` 回放冻结的合成知识构建轨迹和找人、找事、日程交接预览；它不接受任意 Excel 作为实时图谱输入，也不会创建真实日程。
- 不分发 Java 服务、WorkSwarm 部署、生产接入、Agent Candidate 构建器、数据工厂或其他仍在演进的模块。代码中为本切片运行所需的内部契约不构成这些能力的完整交付。

## 安装

要求 Python 3.11.4–3.13。新包使用 `openjiuwen==0.1.19.post3`，与当前意图和日程包使用的 0.1.16 不同，**请为本包创建独立虚拟环境**。

```powershell
python -m venv .venv
.\.venv\Scripts\python -m pip install -e ../base
.\.venv\Scripts\python -m pip install -e ".[test]"
```

Linux/macOS 将 Python 路径替换为 `.venv/bin/python`。安装需访问可信 Python 包源；离线环境需先准备经核验的完整依赖包。OpenSearch 接入另安装 `.[retrieval]`，参见 [依赖与运行边界](docs/delivery/retrieval-dependencies.md) 和 [本地服务说明](deploy/opensearch/README.md)。

## 使用

从本目录运行：

```powershell
.\.venv\Scripts\python examples/hybrid_retrieval_demo.py
.\.venv\Scripts\python examples/concept-ui/server.py
```

第一个示例只使用合成数据，在内存中建立投影并验证未授权主体无法读取证据。第二个命令仅监听 `127.0.0.1:8799`；访问 `/joint-review` 查看知识构建轨迹，操作步骤和边界见 [概念机说明](examples/concept-ui/README.md)。

## 测试与安全边界

```powershell
.\.venv\Scripts\python -m pytest tests/candidate tests/source tests/routing_policy tests/governance/test_retrieval_quality.py tests/integration/test_feat027_content_sources.py tests/integration/test_feat028_routing_governance.py tests/test_concept_ui_knowledge_build.py tests/test_concept_ui_story.py tests/test_concept_ui_api.py tests/evaluation/test_query_admission.py tests/query/test_timezone_fallback.py -q -p no:cacheprovider
```

测试使用合成资料；真实 OpenSearch 集成测试需单独配置并执行。参考容器关闭安全插件，只用于本地回环，不能用于共享或生产环境。不应提交真实工作簿、密钥、业务记录或本地日志。
