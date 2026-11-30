# openJiuwen Agent Solution

openJiuwen Agent Solution 提供行业智能体应用的开发文档和示例，帮助开发者快速创建、运行并发布 Agent 服务。

## 5 分钟上手

先运行一个最小工程，确认本地环境和基础服务可以正常工作。Java 和 Python 可以按你的技术栈二选一。

### Java

1. 准备 Java 17 和 Maven。
2. 查看 [Java 版本兼容与依赖坐标](docs-java/compatibility.md)，确认推荐版本。
3. 进入 [Java 独立最小工程](docs-java/examples/minimal-agent-service/)。
4. 执行 `mvn test` 和 `mvn package`。
5. 启动服务后验证健康检查和一次真实调用。

更完整的路径、验证顺序和交付证据见 [Java Quick Start](docs-java/quick-start/overview.md)。

### Python

1. 准备 Python 3.11 或更高版本。
2. 查看 [Python 版本兼容与运行基线](docs-python/compatibility.md)，按说明安装 Python 运行依赖。
3. 进入 [Python 独立最小工程](docs-python/examples/minimal-agent-service/)。
4. 执行 `pip install -e ".[test]"` 和 `pytest`。
5. 启动服务后验证 Agent Card 和一次真实请求。

更完整的路径、验证顺序和运行前置见 [Python Quick Start](docs-python/quick-start/overview.md)。

## 选择开发路径

| 你的目标 | Java 入口 | Python 入口 |
| --- | --- | --- |
| 第一次跑通 Agent 服务 | [Java Quick Start](docs-java/quick-start/overview.md) | [Python Quick Start](docs-python/quick-start/overview.md) |
| 从零开发 Agent | [Java 新建 Agent](docs-java/quick-start/build-first-agent.md) | [Python 新建 Agent](docs-python/quick-start/build-first-agent.md) |
| 已有 Agent，需要服务化 | [Java 已有 Agent 服务化](docs-java/quick-start/publish-agent-service.md) | [Python 已有 Agent 服务化](docs-python/quick-start/publish-agent-service.md) |
| 默认能力不够，需要扩展框架能力 | [Java SPI 二开](docs-java/quick-start/extend-openjiuwen.md) | [Python SPI 二开](docs-python/quick-start/extend-openjiuwen.md) |
| 按场景增加能力 | [Java How-to](docs-java/how-to/overview.md) | [Python How-to](docs-python/how-to/overview.md) |

## 文档入口

| 文档 | Java | Python | 用途 |
| --- | --- | --- | --- |
| 版本与依赖 | [compatibility](docs-java/compatibility.md) | [compatibility](docs-python/compatibility.md) | 确认语言版本、框架版本和推荐依赖版本 |
| Quick Start | [quick-start](docs-java/quick-start/overview.md) | [quick-start](docs-python/quick-start/overview.md) | 快速上手、案例教学 |
| 开发指南 | [how-to](docs-java/how-to/overview.md) | [how-to](docs-python/how-to/overview.md) | Agent 构造、能力叠加、部署运行和平台协作 |
| 示例工程 | [examples](docs-java/examples/overview.md) | [examples](docs-python/examples/overview.md) | 复制完整骨架或最小工程 |
| 增量片段 | [snippets](docs-java/snippets/overview.md) | [snippets](docs-python/snippets/overview.md) | 在已有工程中新增、替换或合并单项能力 |
| API | [api](docs-java/api/overview.md) | [api](docs-python/api/overview.md) | 查看可直接调用的公开接口 |
| SPI | [spi](docs-java/spi/overview.md) | [spi](docs-python/spi/overview.md) | 默认能力不足时选择扩展点 |
| 工程规范 | [conventions](docs-java/conventions/project-conventions.md) | [conventions](docs-python/conventions/project-conventions.md) | 确认目录结构、依赖方向、代码生成和目录边界 |
| 架构背景 | [architecture](docs-java/architecture/00-OpenJiuwen技术架构总览.md) | [architecture](docs-python/architecture/00-OpenJiuwen技术架构总览.md) | 理解核心仓库和运行链路的关系 |

## 推荐阅读顺序

1. 先从根目录的 **5 分钟上手** 跑通最小工程。
2. 再进入对应语言的 [Java Quick Start](docs-java/quick-start/overview.md) 或 [Python Quick Start](docs-python/quick-start/overview.md)。
3. 需要增加具体能力时，从 How-to 总览进入任务页。
4. 需要复制代码时，先看示例工程；只改一项能力时，再看增量片段。
5. 直接调用框架能力看 API；默认能力不足、需要扩展框架能力时看 SPI。
6. 落代码前核对工程规范；需要理解设计背景时再看架构文档。

## 源码仓库

开发时请以本文档列出的版本为准；源码仓库主要用于排查实现细节。

| 仓库 | 语言 / 模块 | 用途 |
| --- | --- | --- |
| [agent-core-java](https://gitcode.com/openJiuwen/agent-core-java) | Java Agent Core | Java Agent 语义、工具、工作流等核心能力 |
| [agent-runtime-java](https://gitcode.com/openJiuwen/agent-runtime-java) | Java Runtime | Java Agent 服务托管与协议适配 |
| [agent-core](https://gitcode.com/openJiuwen/agent-core) | Python Agent Core | Python `openjiuwen` 包对应源码参考 |
| [agent-solution](https://gitcode.com/openJiuwen/agent-solution) | 解决方案与 Python runtime | 行业解决方案主仓；Python runtime 位于 `common/agent-runtime-ext-python` |
