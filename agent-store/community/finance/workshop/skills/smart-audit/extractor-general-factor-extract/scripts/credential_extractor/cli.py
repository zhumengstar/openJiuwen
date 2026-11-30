"""CLI 命令行工具"""

import base64
import json
from pathlib import Path

import click

from .core import CredentialExtractor
from .storage import PromptStorageManager

# 支持的图片格式
IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png", ".gif", ".bmp", ".webp", ".tiff", ".pdf"}
BASE64_EXTENSIONS = {".b64", ".base64"}


def load_image_as_base64(image_path: str) -> str:
    """
    加载图片文件并转换为 Base64 编码

    支持以下输入格式：
    - 图片文件路径 (.jpg, .png, .pdf 等)：自动编码
    - Base64 文件路径 (.b64)：直接读取内容
    - Base64 字符串：直接使用

    Args:
        image_path: 图片路径或 Base64 字符串

    Returns:
        Base64 编码字符串

    Raises:
        ValueError: 文件不存在或无法读取
    """
    path = Path(image_path)

    # 如果路径不存在，可能是直接的 Base64 字符串
    if not path.exists():
        # 验证是否为有效的 Base64
        try:
            base64.b64decode(image_path.strip(), validate=True)
            return image_path.strip()
        except Exception as e:
            raise ValueError(f"图片路径不存在且不是有效的 Base64 字符串: {image_path}") from e

    # 检查文件扩展名
    ext = path.suffix.lower()

    # Base64 文件：直接读取内容
    if ext in BASE64_EXTENSIONS:
        try:
            with open(path, encoding="utf-8") as f:
                return f.read().strip()
        except Exception as e:
            raise ValueError(f"读取 Base64 文件失败: {path}, 错误: {e}") from e

    # 图片文件：进行 Base64 编码
    if ext in IMAGE_EXTENSIONS or ext == "":
        try:
            with open(path, "rb") as f:
                image_bytes = f.read()
            return base64.b64encode(image_bytes).decode("utf-8")
        except Exception as e:
            raise ValueError(f"读取图片文件失败: {path}, 错误: {e}") from e

    # 其他文件类型：尝试作为图片处理
    try:
        with open(path, "rb") as f:
            image_bytes = f.read()
        return base64.b64encode(image_bytes).decode("utf-8")
    except Exception as e:
        raise ValueError(f"无法处理文件: {path}, 错误: {e}") from e


@click.group()
@click.version_option(version="0.1.0")
def cli():
    """凭证信息提取器 CLI"""
    pass


@cli.command()
@click.option("--type", "-t", "credential_type", required=True, help="凭证类型（如 '信用证'、'发票'）")
@click.option(
    "--images",
    "-i",
    required=True,
    help="图片路径列表（逗号分隔）。支持：.jpg/.png/.pdf 等图片文件、.b64 Base64文件、或直接传入Base64字符串",
)
@click.option("--vl-api-key", required=True, help="VL 模型 API Key")
@click.option("--vl-url", required=True, help="VL 模型 API URL")
@click.option("--vl-model", required=True, help="VL 模型名称")
@click.option("--vl-timeout", default=600, help="VL 模型请求超时（秒）")
@click.option("--prompts-dir", default=None, help="Prompt 配置目录路径")
@click.option("--skills-dir", default=None, help="Skill 目录路径")
@click.option("--custom-prompt", default=None, help="自定义提取 Prompt，传入时将覆盖默认配置和专用 Skill 的 Prompt")
@click.option("--output", "-o", default=None, help="输出文件路径（JSON 格式）")
@click.option("--verbose", "-v", is_flag=True, help="显示详细输出")
def extract(**kwargs):
    """
    提取凭证信息

    示例用法：
        # 使用图片文件路径
        credential-extractor extract --type 信用证 --images /path/to/lc.jpg,/path/to/lc2.png ...

        # 使用 Base64 文件
        credential-extractor extract --type 信用证 --images /path/to/image.b64 ...

        # 直接传入 Base64 字符串
        credential-extractor extract --type 信用证 --images iVBORw0KGgoAAAANSUhEUgAA... ...
    """
    credential_type = kwargs["credential_type"]
    images = kwargs["images"]
    vl_api_key = kwargs["vl_api_key"]
    vl_url = kwargs["vl_url"]
    vl_model = kwargs["vl_model"]
    vl_timeout = kwargs["vl_timeout"]
    prompts_dir = kwargs["prompts_dir"]
    skills_dir = kwargs["skills_dir"]
    custom_prompt = kwargs["custom_prompt"]
    output = kwargs["output"]
    verbose = kwargs["verbose"]

    # 解析并加载图片
    image_list: list[str] = []

    click.echo(f"正在加载图片...")
    for img_path in images.split(","):
        img_path = img_path.strip()
        try:
            base64_str = load_image_as_base64(img_path)
            image_list.append(base64_str)
            # 显示加载信息
            path = Path(img_path)
            if path.exists():
                click.echo(f"  ✓ 已加载: {img_path} ({len(base64_str)} 字符)")
            else:
                click.echo(f"  ✓ 已解析 Base64 字符串 ({len(base64_str)} 字符)")
        except ValueError as e:
            click.echo(f"  ✗ 加载失败: {e}", err=True)
            raise click.exceptions.Exit(1)
    click.echo(f"共加载 {len(image_list)} 张图片")

    # 构建 VL 配置
    vl_config = {"api_key": vl_api_key, "api_url": vl_url, "model": vl_model, "timeout": vl_timeout}

    # 执行提取
    extractor = CredentialExtractor(prompts_dir, skills_dir)
    result = extractor.extract(
        {
            "credential_type": credential_type,
            "images": image_list,
            "vl_config": vl_config,
            "custom_prompt": custom_prompt,
        }
    )

    # 输出结果
    result_json = json.dumps(result.model_dump(), indent=2, ensure_ascii=False)

    if output:
        with open(output, "w", encoding="utf-8") as f:
            f.write(result_json)
        click.echo(f"结果已保存到: {output}")
    else:
        click.echo(result_json)

    # 非成功状态退出码为 1
    if not result.success:
        raise click.exceptions.Exit(1)


@cli.command()
@click.option("--prompts-dir", default=None, help="Prompt 配置目录路径")
@click.option("--skills-dir", default=None, help="Skill 目录路径")
def list_types(prompts_dir: str | None, skills_dir: str | None):
    """列出支持的凭证类型"""
    extractor = CredentialExtractor(prompts_dir, skills_dir)
    types = extractor.list_available_types()

    if types:
        click.echo("支持的凭证类型:")
        for t in types:
            click.echo(f"  - {t}")
    else:
        click.echo("暂无支持的凭证类型")


@cli.command("sync-prompt")
@click.option("--type", "-t", "credential_type", required=True, help="凭证类型名称（如 '信用证'、'发票'）")
@click.option("--prompt-file", "-f", default=None, help="Prompt 文件路径（.md 格式）")
@click.option("--prompt-text", default=None, help="Prompt 内容（直接从命令行传入）")
@click.option("--version", default="1.0.0", help="版本号（默认 '1.0.0'）")
@click.option("--storage-mode", default="auto", help="存储模式：sqlite | mysql | auto")
@click.option("--sqlite-path", default=None, help="SQLite 数据库路径")
@click.option("--mysql-conn", default=None, help="MySQL 连接字符串")
@click.option("--prompts-dir", default=None, help="Prompt 配置目录路径（文件回退）")
@click.option("--skills-dir", default=None, help="Skill 目录路径")
@click.option("--no-overwrite", is_flag=True, help="不覆盖已存在的版本")
@click.option("--activate", is_flag=True, help="同步后立即激活该版本")
def sync_prompt_cmd(**kwargs):
    """
    同步 Prompt 配置到数据库

    支持两种方式传入 prompt 内容：
    1. --prompt-file: 指定一个 .md 文件
    2. --prompt-text: 直接传入 prompt 文本

    示例：
        # 从文件同步（默认 SQLite）
        credential-extractor sync-prompt --type 新凭证 --prompt-file /path/to/prompt.md

        # 从文本同步，指定版本
        credential-extractor sync-prompt --type 新凭证 --prompt-text "请从图像中提取..." --version 2.0.0

        # 使用 MySQL
        credential-extractor sync-prompt --type 新凭证 \
            --prompt-file prompt.md --storage-mode mysql \
            --mysql-conn "mysql://..."
    """
    credential_type = kwargs["credential_type"]
    prompt_file = kwargs["prompt_file"]
    prompt_text = kwargs["prompt_text"]
    version = kwargs["version"]
    storage_mode = kwargs["storage_mode"]
    sqlite_path = kwargs["sqlite_path"]
    mysql_conn = kwargs["mysql_conn"]
    prompts_dir = kwargs["prompts_dir"]
    skills_dir = kwargs["skills_dir"]
    no_overwrite = kwargs["no_overwrite"]
    activate = kwargs["activate"]

    # 获取 prompt 内容
    if prompt_file and prompt_text:
        click.echo("错误: --prompt-file 和 --prompt-text 不能同时使用", err=True)
        raise click.exceptions.Exit(1)
    if prompt_file:
        path = Path(prompt_file)
        if not path.exists():
            click.echo(f"错误: 文件不存在: {prompt_file}", err=True)
            raise click.exceptions.Exit(1)
        try:
            with open(path, encoding="utf-8") as f:
                content = f.read()
        except Exception as e:
            click.echo(f"错误: 读取文件失败: {e}", err=True)
            raise click.exceptions.Exit(1)
    elif prompt_text:
        content = prompt_text
    else:
        click.echo("错误: 请指定 --prompt-file 或 --prompt-text", err=True)
        raise click.exceptions.Exit(1)
    # 初始化存储管理器
    storage_manager = PromptStorageManager(
        mode=storage_mode,
        sqlite_path=sqlite_path,
        mysql_connection_info=mysql_conn,
    )

    # 执行同步
    extractor = CredentialExtractor(prompts_dir, skills_dir, storage_manager)
    result = extractor.sync_prompt(
        {
            "credential_type": credential_type,
            "prompt_content": content,
            "overwrite": not no_overwrite,
            "version": version,
            "activate": activate,
        }
    )

    if result.get("success"):
        click.echo(f"成功: {result.get('message')}")
        click.echo(f"  版本: {result.get('version')}")
        click.echo(f"  大小: {result.get('size', 0)} bytes")
    else:
        click.echo(f"失败: {result.get('message')}", err=True)
        raise click.exceptions.Exit(1)


@cli.command("query-prompt")
@click.option("--type", "-t", default=None, help="凭证类型名称（可选），不传则列出所有")
@click.option("--version", default=None, help="版本号（可选），不传则列出所有版本")
@click.option("--storage-mode", default="auto", help="存储模式：sqlite | mysql | auto")
@click.option("--sqlite-path", default=None, help="SQLite 数据库路径")
@click.option("--mysql-conn", default=None, help="MySQL 连接字符串")
@click.option("--prompts-dir", default=None, help="Prompt 配置目录路径（文件回退）")
@click.option("--skills-dir", default=None, help="Skill 目录路径")
@click.option("--json", "as_json", is_flag=True, help="以 JSON 格式输出")
def query_prompt_cmd(**kwargs):
    """
    查询 Prompt 配置

    示例：
        # 列出所有 Prompt
        credential-extractor query-prompt

        # 查询某类型的所有版本
        credential-extractor query-prompt --type 进账单

        # 查询指定版本
        credential-extractor query-prompt --type 进账单 --version 1.0.0

        # JSON 输出
        credential-extractor query-prompt --type 信用证 --json
    """
    credential_type = kwargs["credential_type"]
    version = kwargs["version"]
    storage_mode = kwargs["storage_mode"]
    sqlite_path = kwargs["sqlite_path"]
    mysql_conn = kwargs["mysql_conn"]
    prompts_dir = kwargs["prompts_dir"]
    skills_dir = kwargs["skills_dir"]
    as_json = kwargs["as_json"]

    # 初始化存储管理器
    storage_manager = PromptStorageManager(
        mode=storage_mode,
        sqlite_path=sqlite_path,
        mysql_connection_info=mysql_conn,
    )

    extractor = CredentialExtractor(prompts_dir, skills_dir, storage_manager)
    result = extractor.query_prompt(credential_type, version)

    if as_json:
        click.echo(json.dumps({"prompts": result, "count": len(result)}, indent=2, ensure_ascii=False))
    elif result:
        click.echo(f"共 {len(result)} 条 Prompt 配置:\n")
        for p in result:
            click.echo(f"  类型: {p.get('credential_type')}")
            click.echo(f"  版本: {p.get('version')}")
            click.echo(f"  来源: {p.get('source')}")
            content = p.get("prompt_content", "")
            preview = content[:80] + "..." if len(content) > 80 else content
            click.echo(f"  预览: {preview}")
            click.echo()
    else:
        click.echo("未找到匹配的 Prompt 配置")
        raise click.exceptions.Exit(1)


@cli.command("activate-prompt")
@click.option("--type", "-t", "credential_type", required=True, help="凭证类型名称")
@click.option("--version", required=True, help="版本号")
@click.option("--storage-mode", default="auto", help="存储模式：sqlite | mysql | auto")
@click.option("--sqlite-path", default=None, help="SQLite 数据库路径")
@click.option("--mysql-conn", default=None, help="MySQL 连接字符串")
@click.option("--prompts-dir", default=None, help="Prompt 配置目录路径（文件回退）")
@click.option("--skills-dir", default=None, help="Skill 目录路径")
def activate_prompt_cmd(**kwargs):
    """
    激活指定版本的 Prompt

    示例：
        credential-extractor activate-prompt --type 银行回单 --version 2.0.0
    """
    credential_type = kwargs["credential_type"]
    version = kwargs["version"]
    storage_mode = kwargs["storage_mode"]
    sqlite_path = kwargs["sqlite_path"]
    mysql_conn = kwargs["mysql_conn"]
    prompts_dir = kwargs["prompts_dir"]
    skills_dir = kwargs["skills_dir"]

    storage_manager = PromptStorageManager(
        mode=storage_mode,
        sqlite_path=sqlite_path,
        mysql_connection_info=mysql_conn,
    )

    extractor = CredentialExtractor(prompts_dir, skills_dir, storage_manager)
    result = extractor.activate_prompt(credential_type, version)

    if result.get("success"):
        click.echo(f"成功: {result.get('message')}")
    else:
        click.echo(f"失败: {result.get('message')}", err=True)
        raise click.exceptions.Exit(1)


@cli.command()
@click.option("--config", "-c", required=True, help="配置文件路径（YAML 格式）")
@click.option("--output", "-o", default=None, help="输出文件路径（JSON 格式）")
def extract_with_config(config: str, output: str | None):
    """
    使用配置文件提取凭证信息

    配置文件示例 (YAML):
        credential_type: 信用证
        images:
          - /path/to/image1.jpg
          - /path/to/image2.png
        vl_config:
          api_key: __YOUR_API_KEY__
          api_url: __YOUR_BASE_URL__
          model: __YOUR_MODEL_NAME__
    """
    import yaml

    config_path = Path(config)
    if not config_path.exists():
        click.echo(f"配置文件不存在: {config}", err=True)
        raise click.exceptions.Exit(1)
    try:
        with open(config_path, encoding="utf-8") as f:
            cfg = yaml.safe_load(f)
    except Exception as e:
        click.echo(f"读取配置文件失败: {e}", err=True)
        raise click.exceptions.Exit(1)
    # 解析并加载图片
    image_list: list[str] = []
    click.echo(f"正在加载图片...")
    for img_path in cfg.get("images", []):
        try:
            base64_str = load_image_as_base64(img_path)
            image_list.append(base64_str)
            path = Path(img_path)
            if path.exists():
                click.echo(f"  ✓ 已加载: {img_path}")
            else:
                click.echo(f"  ✓ 已解析 Base64 字符串")
        except ValueError as e:
            click.echo(f"  ✗ 加载失败: {e}", err=True)
            raise click.exceptions.Exit(1)
    click.echo(f"共加载 {len(image_list)} 张图片")

    # 执行提取
    extractor = CredentialExtractor(cfg.get("prompts_dir"), cfg.get("skills_dir"))

    vl_config = cfg.get("vl_config", {})
    result = extractor.extract(
        cfg.get("credential_type"), image_list, vl_config, custom_prompt=cfg.get("custom_prompt")
    )

    result_json = json.dumps(result.model_dump(), indent=2, ensure_ascii=False)

    if output:
        with open(output, "w", encoding="utf-8") as f:
            f.write(result_json)
        click.echo(f"结果已保存到: {output}")
    else:
        click.echo(result_json)

    if not result.success:
        raise click.exceptions.Exit(1)


@cli.command("to-base64")
@click.argument("images", nargs=-1, required=True)
@click.option("--output", "-o", default=None, help="输出文件路径（每个图片生成一个 .b64 文件）")
@click.option("--combine", "-c", is_flag=True, help="将所有图片合并输出到一个文件")
def to_base64(images: list[str], output: str | None, combine: bool):
    """
    将图片文件转换为 Base64 编码

    示例用法：
        # 单个图片转换
        credential-extractor to-base64 image.jpg

        # 多个图片转换，输出到指定目录
        credential-extractor to-base64 img1.jpg,img2.png --output ./base64/

        # 合并输出到一个文件
        credential-extractor to-base64 img1.jpg,img2.png --combine --output images.b64
    """
    results = []

    for img_path in images:
        img_path = img_path.strip()
        path = Path(img_path)

        if not path.exists():
            click.echo(f"✗ 文件不存在: {img_path}", err=True)
            continue

        try:
            with open(path, "rb") as f:
                image_bytes = f.read()
            base64_str = base64.b64encode(image_bytes).decode("utf-8")
            results.append((path, base64_str))
            click.echo(f"✓ 已转换: {img_path} -> {len(base64_str)} 字符")
        except Exception as e:
            click.echo(f"✗ 转换失败: {img_path}, 错误: {e}", err=True)

    if not results:
        click.echo("没有成功转换的图片", err=True)
        raise click.exceptions.Exit(1)
    # 输出结果
    if combine and output:
        # 合并输出到一个文件
        output_path = Path(output)
        with open(output_path, "w", encoding="utf-8") as f:
            for _, b64 in results:
                f.write(b64 + "\n")
        click.echo(f"已保存合并结果到: {output}")
    elif output:
        # 每个图片单独输出
        output_dir = Path(output)
        if not output_dir.exists():
            output_dir.mkdir(parents=True, exist_ok=True)

        for path, b64 in results:
            b64_file = output_dir / f"{path.stem}.b64"
            with open(b64_file, "w", encoding="utf-8") as f:
                f.write(b64)
            click.echo(f"已保存: {b64_file}")
    else:
        # 直接打印到终端
        click.echo("\n=== Base64 编码结果 ===")
        for path, b64 in results:
            click.echo(f"\n# {path.name}")
            click.echo(b64)


def main():
    """CLI 入口"""
    cli()


if __name__ == "__main__":
    main()
