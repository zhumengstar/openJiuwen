# Email Client Skill

## 概述

邮件客户端技能包，支持多种邮箱类型，用于搜索、导出邮件清单并下载附件。所有客户端采用统一的两步工作流：

1. **导出邮件清单** → `emails_{date}.json`（可读日期格式）
2. **下载附件** → `attachments/{email_id}/` 子目录

## 支持的邮箱类型

| 类型 | 协议 | 文件 | 适用场景 |
|------|------|------|----------|
| 公司(Coremail) | REST API | `scripts/coremail_email.py` | 公司邮件系统 / Coremail 兼容系统 |
| 126邮箱 | IMAP | `scripts/mail126_imap.py` | 126邮箱，推荐使用 |
| 126邮箱 | POP3 | `scripts/mail126_pop3.py` | 126邮箱备用方案 |

## 项目结构

```
email-client/
├── skill.md                       # 技能说明文档
├── config/                        # 配置目录
│   ├── .env                       # 敏感配置（账号密码）- 不提交Git
│   ├── .gitignore                 # Git忽略规则
│   ├── config.json                # 非敏感配置（服务器地址等）
│   └── config.example.json        # 配置模板
├── scripts/                       # 脚本目录
│   ├── __init__.py
│   ├── config_loader.py           # 配置加载器
│   ├── base_client.py             # 基础客户端类
│   ├── coremail_email.py          # 公司邮件客户端
│   ├── mail126_imap.py            # 126邮箱 IMAP 客户端
│   └── mail126_pop3.py            # 126邮箱 POP3 客户端
├── references/
│   └── README.md
├── assets/
│   └── .gitkeep
└── tests/
    └── ...
```

## 配置管理

### 配置优先级

```
命令行参数 > .env 环境变量 > config.json > 代码默认值
```

### .env（敏感信息，不提交Git）

```env
# 126邮箱
EMAIL_126_ACCOUNT=__YOUR_EMAIL__
EMAIL_126_PASSWORD=__YOUR_PASSWORD__

# Coremail
COREMAIL_ACCOUNT=demo_user@example.com
COREMAIL_PASSWORD=__YOUR_PASSWORD__
COREMAIL_BASE_URL=http://localhost:18081

# 通用
OUTPUT_DIR=./output
```

### config.json（非敏感配置）

```json
{
  "imap": { "host": "imap.126.com", "port": 993, "ssl": true, "timeout": 30 },
  "pop3": { "host": "pop.126.com", "port": 995, "ssl": true, "timeout": 30 },
  "coremail": { "base_url": "http://localhost:18081", "timeout": 30 },
  "output_dir": "./output",
  "date_format": "%Y-%m-%d",
  "search": { "limit": 10000, "has_attachment": true },
  "attachments": { "auto_unzip": true, "subdir": "attachments" }
}
```

### 使用配置加载器

```python
from scripts.config_loader import get_config

config = get_config()

# 获取服务器配置
imap_config = config.get_imap_config()      # {'host': 'imap.126.com', 'port': 993, ...}
pop3_config = config.get_pop3_config()      # {'host': 'pop.126.com', 'port': 995, ...}
coremail_config = config.get_coremail_config()  # {'base_url': '...', 'timeout': 30}

# 获取账号密码
cred_126 = config.get_credentials('126')        # {'account': '...', 'password': '...'}
cred_coremail = config.get_credentials('coremail')

# 获取其他配置
output_dir = config.get_output_dir()
search_config = config.get_search_config()
```

## 快速开始

### 1. 导入客户端

```python
from scripts import CoremailEmailClient, Mail126Client, Mail126POP3Client
from scripts.config_loader import get_config
```

### 2. 统一两步工作流（支持增量下载）

所有三个客户端均支持相同的两步操作：导出清单 + 下载附件。

```python
client = CoremailEmailClient('demo_user@example.com', '__YOUR_PASSWORD__')
if client.login():
    try:
        # 步骤1: 导出邮件清单到 JSON
        client.export_emails_to_json('2026-07-20', './output')
        
        # 步骤2: 下载附件到 attachments 子目录（增量模式）
        result = client.download_email_details('2026-07-20', './output', incremental=True)
        print(f"新增: {result['new']}, 跳过: {result['skipped']}, 失败: {result['failed']}")
    finally:
        client.logout()
```

### 3. 增量下载机制

为避免重复处理邮件，客户端支持**增量下载**：

- **历史记录**：自动记录已处理的邮件ID到 `processed_emails.json`
- **智能跳过**：再次执行时自动跳过已处理的邮件
- **详细统计**：返回新增/跳过/失败数量统计

```python
# 返回结果示例
{
    'success': True,
    'total': 10,        # 总邮件数
    'new': 3,           # 本次新增处理
    'skipped': 7,       # 跳过（已处理）
    'failed': 0,        # 失败
    'skipped_ids': ['id1', 'id2', ...]  # 跳过的邮件ID列表
}
```

如需强制重新处理所有邮件，设置 `incremental=False`：

```python
client.download_email_details('2026-07-20', './output', incremental=False)
```

### 4. 输出目录结构

```
output/
├── emails_2026-07-20.json         # 邮件清单（可读日期）
├── processed_emails.json          # 已处理邮件记录（增量模式）
└── attachments/                    # 附件按邮件ID分目录
    ├── email_id_1/
    │   ├── 附件1.zip
    │   └── 附件2.xlsx
    ├── email_id_2/
    │   └── 附件3.rar
    └── ...
```

### 4. 邮件清单 JSON 格式

```json
{
  "date": "2026-07-20",
  "total": 21,
  "emails": [
    {
      "id": "af634bfc3f7138ef",
      "subject": "示例证券普通对账单",
      "from": "broker@mock.local",
      "sentDate": "2026-07-20 19:18:28",
      "receivedDate": "2026-07-20 19:18:28",
      "hasAttachment": true,
      "size": 5754
    }
  ]
}
```

## 命令行使用

三个客户端使用统一的命令行参数格式：

### Coremail

```bash
python scripts/coremail_email.py \
  -a "demo_user@example.com" -p "__YOUR_PASSWORD__" \
  --base-url "http://localhost:18081" \
  --date "2026-07-20" \
  --output-dir "./output"
```

### 126邮箱 IMAP

```bash
python scripts/mail126_imap.py \
  -a "__YOUR_EMAIL__" -p "__YOUR_PASSWORD__" \
  --date "2026-07-20" \
  --output-dir "./output"
```

### 126邮箱 POP3

```bash
python scripts/mail126_pop3.py \
  -a "__YOUR_EMAIL__" -p "__YOUR_PASSWORD__" \
  --date "2026-07-20" \
  --output-dir "./output"
```

### 通用参数

| 参数 | 说明 | 适用 |
|------|------|------|
| `-a, --account` | 邮箱账号 | 全部 |
| `-p, --password` | 邮箱密码/授权码 | 全部 |
| `--date` | 目标日期 (YYYY-MM-DD) | 全部 |
| `--start-date` | 开始日期 (YYYY-MM-DD) | 全部 |
| `--end-date` | 结束日期 (YYYY-MM-DD) | 全部 |
| `--output-dir` | 输出目录（默认 `./output`） | 全部 |
| `--base-url` | Coremail 服务器地址 | Coremail |
| `--keyword` | 搜索关键字 | 全部 |
| `--folder` | 邮件文件夹（默认 INBOX） | IMAP |

> `--date` 等同于同时指定 `--start-date` 和 `--end-date` 为同一天。

## API 参考

### 通用方法（三个客户端统一）

| 方法 | 说明 |
|------|------|
| `login()` → `bool` | 登录邮箱 |
| `logout()` | 登出邮箱 |
| `search_emails(**kwargs)` → `List[Dict]` | 搜索邮件 |
| `download_attachment(email_id, filename, save_path)` → `bool` | 下载单个附件 |
| `download_all_attachments(email_id, output_dir)` → `List[str]` | 下载全部附件 |
| `export_emails_to_json(date, output_dir)` → `bool` | 导出邮件清单到JSON |
| `download_email_details(date_str, project_path, incremental=True)` → `Dict` | 按清单下载附件（增量模式） |
| `search_and_download_attachments(...)` → `Dict` | 搜索并下载（通用实现，支持增量） |

### search_emails 参数

| 参数 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `keyword` | str | `''` | 搜索关键字 |
| `start_date` | str | `None` | 开始日期 (YYYY-MM-DD) |
| `end_date` | str | `None` | 结束日期 (YYYY-MM-DD) |
| `has_attachment` | bool | `False` | 是否只返回有附件的邮件 |
| `limit` | int | `10000` | 返回数量上限 |

### Coremail 特有方法

| 方法 | 说明 |
|------|------|
| `list_emails(folder, limit, date)` | 列出邮件（支持 Coremail 日期格式 YYYYMMDD） |
| `get_email_content(email_id)` | 获取邮件完整内容和附件列表 |

### 126 IMAP 特有方法

| 方法 | 说明 |
|------|------|
| `list_folders()` | 获取文件夹列表 |
| `select_folder(folder)` | 选择文件夹 |
| `get_email_content(email_id)` | 获取邮件正文和附件信息 |

### 126 POP3 特有方法

| 方法 | 说明 |
|------|------|
| `list_emails(limit)` | 列出所有邮件（仅通过头部获取） |
| `get_email_content(email_id)` | 获取完整邮件内容 |

> POP3 协议不支持服务器端搜索，所有搜索（关键字、日期过滤）在客户端本地进行。

## 邮件系统 API 兼容

`CoremailEmailClient` 按「认证 → 会话 → 邮箱操作」的通用模式实现，覆盖以下能力：

| 功能 | 说明 |
|------|------|
| 认证 Token 获取 | 换取访问凭据 |
| 登录会话 | 建立会话 SID |
| 邮件列表 / 搜索 | 按条件筛选邮件 |
| 邮件详情 / 附件下载 | 读取内容与附件 |

具体端点路径由本地 webmail Mock 服务器（`dryrun/webmail/app.py`）定义，不在本文档展开。

通过 `base_url` 参数可指向本地 webmail Mock 服务器（默认 `http://localhost:18081`）进行测试开发。

## 示例场景

### 场景1: 使用配置自动填充账号（增量模式）

```python
from scripts import Mail126Client
from scripts.config_loader import get_config

config = get_config()
cred = config.get_credentials('126')

client = Mail126Client(cred['account'], cred['password'])
if client.login():
    try:
        client.export_emails_to_json('2026-07-20', config.get_output_dir())
        # 增量下载：只处理新增邮件
        result = client.download_email_details('2026-07-20', config.get_output_dir())
        print(f"本次新增: {result['new']}, 跳过: {result['skipped']}")
    finally:
        client.logout()
```

### 场景2: 批量下载多日邮件（增量模式）

```python
from scripts import CoremailEmailClient

client = CoremailEmailClient('demo_user@example.com', '__YOUR_PASSWORD__')
if client.login():
    try:
        for date in ['2026-07-18', '2026-07-19', '2026-07-20']:
            client.export_emails_to_json(date, './output')
            # 增量下载，避免重复处理
            result = client.download_email_details(date, './output')
            print(f"{date}: 新增{result['new']}封, 跳过{result['skipped']}封")
    finally:
        client.logout()
```

### 场景3: 按关键字搜索并下载（增量模式）

```python
from scripts import Mail126Client

client = Mail126Client('user@126.com', '__YOUR_PASSWORD__')
if client.login():
    try:
        result = client.search_and_download_attachments(
            keyword='对账单',
            start_date='2026-07-01',
            end_date='2026-07-20',
            output_dir='./output',
            incremental=True  # 启用增量下载
        )
        
        print(f"找到 {result['emails_found']} 封邮件")
        print(f"本次新增处理: {result['new']}")
        print(f"跳过（已处理）: {result['skipped']}")
        print(f"下载附件数: {result['attachments_downloaded']}")
    finally:
        client.logout()
```

### 场景4: 强制重新处理所有邮件

```python
# 设置 incremental=False 强制重新处理所有邮件
result = client.download_email_details('2026-07-20', './output', incremental=False)
print(f"强制重新处理: {result['total']} 封邮件")
```

## 注意事项

1. **授权码**: 126邮箱需在邮箱设置中开启 IMAP/POP3 服务并生成授权码（非登录密码）
2. **IMAP ID**: 126邮箱的 IMAP 客户端登录后自动发送 ID 命令（RFC 2971），避免 "Unsafe Login" 错误
3. **POP3 限制**: POP3 不支持服务器端搜索，关键字和日期过滤在本地完成
4. **日期格式**: JSON 导出使用可读格式 `YYYY-MM-DD HH:MM:SS`，自动处理时区转换
5. **编码**: 自动处理 MIME 编码、折叠邮件头、中文邮件头解码
6. **文件名**: 自动清理非法字符（`<>:"|?*`）和控制字符
7. **配置安全**: `.env` 文件包含敏感信息，已在 `.gitignore` 中排除

## 故障排除

### 登录失败
- 检查账号密码是否正确
- 126邮箱需要使用授权码而非登录密码
- 126邮箱需要先在邮箱设置中开启 IMAP/POP3 服务
- 检查网络连接

### 搜索无结果
- 确认日期范围正确
- 检查关键字是否匹配
- POP3 日期过滤需确保邮件日期包含时区信息

### 附件下载失败
- 检查磁盘空间
- 确认目录有写入权限
- 检查文件名是否包含非法字符（自动清理）