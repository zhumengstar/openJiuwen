# frontend - nginx 静态前端

基于 `nginx:alpine` 的手机银行智能助手前端，提供登录页 + 聊天主界面 + 转账流程演示。

## 文件清单

| 文件/目录 | 说明 |
|---|---|
| `html/` | 前端静态资源（`index.html` + `config.js` + `local-data.js` + `src/` JS/CSS）|
| `default.conf` | nginx 配置模板（含 `${SERVER_IP}` / `${BACKEND_HOST}` / `${BACKEND_PORT}` 占位符，部署时由 `deploy.sh` 替换）|
| `default.conf.v2` | nginx 备用配置（旧版本，未变量化，仅参考）|
| `Dockerfile` | 前端容器镜像构建（基于 `nginx:alpine`，HTTP-only）|
| `ssl/` | SSL 证书目录（已清空，如需 HTTPS 自行放入证书并改 `default.conf`）|

## 核心前端文件（`html/` 下）

| 文件 | 说明 |
|---|---|
| `index.html` | 登录页 + 聊天主界面 |
| `config.js` | Agent 连接配置（`url: '/api/query'`）、Mock 开关 |
| `local-data.js` | 业务报文 mock 数据（示例卡号 / 示例银行 / 客户A 等，见下方说明）|
| `src/bank-frontend.js` | 前端主逻辑（含示例语音识别示例，占位符待部署注入）|
| `src/bank-backend.js` | 前端后端交互层（fetch `/api/query`）|
| `src/bank-app.js` | APP 初始化（登录验证、会话管理、`crypto.getRandomValues` 生成会话 ID）|
| `src/log-panel.js` | 日志面板 |
| `src/style.css` | 样式 |

## Mock 数据说明

`local-data.js` 中的卡号、银行名、客户姓名、手机号均为**示例数据**。如需用真实测试数据，通过 `deploy/.env` 的 `LOCAL_DATA_HOST_PATH` 单文件挂载覆盖，不要直接编辑源文件。详见 [`../README.md`](../README.md#local-datajs-mock-数据说明)。

## 语音识别说明

`bank-frontend.js` 中集成了示例语音识别作为**示例实现**，非强制依赖。部署时通过 `deploy/.env` 的 `VOICE_*` 变量注入凭证，或改用其他语音服务。详见 [`../README.md`](../README.md#语音识别服务说明示例非强制)。

## Docker 构建

```bash
docker build -t mobilebank_frontend .
```

镜像不含静态资源（运行时通过 `-v` 挂载 `html/` 目录），也不含 nginx 配置（运行时由 `deploy.sh` 生成 `default.conf.generated` 并挂载）。详见 [`../deploy/`](../deploy/)。
