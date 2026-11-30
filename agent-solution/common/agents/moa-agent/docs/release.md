# 发布构建

## 元数据

当前坐标为 `com.moaagent:moa-agent:0.1.3`，版本继承根 POM 的 `revision`，packaging 为 `jar`。
POM 已显式声明 name、description、url、licenses、developers 和 scm。
项目及 SCM 地址统一使用后续迁入的 `openJiuwen/agent-solution` GitCode 仓库，当前本地 Git remote 不变。
Apache License 2.0 和开发者 `liubin` 已在 POM 中声明，正式发布前须确认适用于本项目。
`scm.tag` 当前为 `HEAD`；正式版本发布时应填写实际发布标签，不在构建时自动创建标签或提交。

## 普通构建

```shell
mvn clean verify
```

默认不启用发布 profile，不生成 Sources/Javadoc 附件，也不调用 GPG。
一次构建生成两个工件：

- `moa-agent-0.1.3.jar`：普通库主工件，业务通过 Maven 坐标引用，不指定 classifier。
- `moa-agent-0.1.3-exec.jar`：附加的可执行应用，包含依赖，使用 `java -jar` 启动。

`install` / `deploy` 同时处理两个工件。两种产物均保留现有应用配置，业务最终应用应提供自己的配置并覆盖默认值，详见 `business-extension.md`。

## 发布构建

```shell
mvn -Pcentral-release clean verify
```

与参考项目保持相同插件版本：

| 插件 | 版本 | 阶段及职责 |
| --- | --- | --- |
| maven-source-plugin | 3.3.0 | package：jar-no-fork，附加源码 JAR |
| maven-javadoc-plugin | 3.7.0 | package：生成并附加 Javadoc JAR |
| maven-gpg-plugin | 3.1.0 | verify：对主 JAR、POM 和附件签名 |

Sources/Javadoc 使用 `sources`、`javadoc` classifier，不替换普通库主 JAR 或 exec 附件。
源码与文档均使用 UTF-8，Javadoc 保留格式/引用校验，只忽略缺失文档项检查。

预期产物位于 `target/`：

- `moa-agent-0.1.3.jar`
- `moa-agent-0.1.3-exec.jar`
- `moa-agent-0.1.3-sources.jar`
- `moa-agent-0.1.3-javadoc.jar`
- 主 JAR、exec/sources/javadoc 三个附件和 POM 对应的 `.asc` 签名

执行到 `package` 只生成附件；必须执行到 `verify` 或之后阶段才触发签名。
发布环境应预先安装 GPG、导入拥有发布权限的私钥，并通过 gpg-agent/安全凭据配置完成解锁。
多密钥环境可使用 `-Dgpg.keyname=<密钥指纹>` 选择密钥；不要把私钥或口令写入 POM、脚本或版本库。

仅验证附件构建、不使用私钥时：

```shell
mvn -Pcentral-release "-Dgpg.skip=true" clean verify
```

该命令没有执行签名，不能把输出当作已签名发布件。
本次只补齐发布元数据和构建/签名，不配置上传目标或自动发布插件，不执行远端上传。
发布到 Maven Central 前，需确认 groupId 命名空间权限、许可证、SCM 标签、依赖可获取性及目标平台要求；
若配置内部仓库，再通过外部 Maven settings 管理认证信息。
