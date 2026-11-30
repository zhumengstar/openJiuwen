# coding: utf-8

"""本地落盘：安全文件名归一、落点校验、解压与结构校验（Feat-Func-005b §5.4、§10.4）。

## 写序固定，不可调换

1. 下载压缩包到该资产目录下的**暂存位置**
2. 核对服务端提供的摘要；不符即删除压缩包并抛校验失败，**不进入下一步**
3. 解压到**同目录下的临时目录**
4. 把临时目录**原子改名**为最终材料目录
5. 删除压缩包

**第 2 步必须在第 3 步之前**：摘要核对的是压缩包字节流，解压之后原始字节流不复存在，
无从核对。本模块承担第 3、4、5 步与第 2 步的摘要计算；第 1 步在默认实现内（它才有
HTTP 客户端）。

**第 3、4 步分开的理由**：直接解压到最终目录时，若进程在解压中途退出，磁盘上会留下
一个「含 SKILL.md 但内容不全」的目录。下次启动扫描到它、校验它（结构校验只看
SKILL.md 是否存在且带前置元数据）会**通过**，于是半成品被当作合格材料移交出去。
改名是文件系统的原子操作，最终目录要么不存在、要么内容完整。

**失败时向「多留垃圾」偏移，不向「少校验一步」偏移**：每一步失败都保留已产生的中间
文件而不强行清理——残留文件只占磁盘，被误用的半成品会进入 Agent 的能力集。
临时目录用可识别的前缀命名，使部署方（以及重启后的扫描）能区分残留与正常材料。

## Skill Hub 的响应是不可信输入

即使 Hub 是自家兄弟模块，它的内容由第三方发布者上传，且中间隔着网络。本模块防三处：
响应字段拼路径、压缩包条目名逃逸、解压后体积。前两处上游只防了后者，第三处上游没有。
"""
from __future__ import annotations

import hashlib
import logging
import re
import shutil
import uuid
import zipfile
from pathlib import Path

from agent_runtime.ports.skill_hub import SkillHubError, SkillHubErrorCategory

_logger = logging.getLogger(__name__)

#: 临时目录与暂存文件的前缀。**扫描本地已有材料时按它跳过**——否则一个解压到一半的
#: 临时目录会被当成材料捞进池子，而 §5.4 的原子改名正是为了防这件事。
STAGING_PREFIX = ".incoming-"

#: 安全文件名的字符白名单。**是白名单不是黑名单**：这两个字段完全由第三方发布者决定，
#: 黑名单守不住名单外的东西（本仓「门禁考核面默认全收」同源）。
_UNSAFE = re.compile(r"[^A-Za-z0-9._-]")

#: 单段文件名长度上限。超了会在落盘时才失败，而那时错误形态是底层的文件系统错误。
_MAX_SEGMENT = 128

#: 读文件的块大小。摘要与解压都按块走，不整包进内存——包体大小不受 runtime 控制。
_CHUNK = 1024 * 1024


def safe_segment(raw: str, *, fallback: str = "material") -> str:
    """把任意字符串归一为**一个**无害的路径片段。

    白名单之外的字符一律删掉；归一后为空、或只剩点号（`.`、`..`）时回落到默认值——
    那两个在文件系统里各有含义，留着等于没归一。

    **前导点号一并去掉**，两个理由：跨目录片段被删掉分隔符后会留下一串点号
    （`../../etc/passwd` → `....etcpasswd`），那串点号没有意义；更要紧的是
    以点号开头的材料目录会与暂存前缀 `STAGING_PREFIX` 同形，而扫描按该前缀跳过——
    一个资产标识若恰好归一成那个形状，它的材料就会**永远扫不进来**，
    且没有任何一处会报错。
    """
    cleaned = _UNSAFE.sub("", (raw or "").strip())[:_MAX_SEGMENT].lstrip(".")
    if not cleaned or cleaned.strip(".") == "":
        return fallback
    return cleaned


def resolve_child(root: Path, *segments: str) -> Path:
    """在落盘根下拼出一个路径，并**校验解析后的落点位于根之下**。

    参数 segments：路径片段，逐段先经 `safe_segment` 归一。
    抛出：落点越出根目录时抛下载失败分类。

    **两道缺一不可**：归一挡住字面量里的跨目录片段，落点校验挡住符号链接一类
    解析后才现形的逃逸。校验的是 `resolve()` 之后的路径，不是拼出来的字面量。
    """
    base = root.resolve()
    candidate = base
    for segment in segments:
        candidate = candidate / safe_segment(segment)
    resolved = candidate.resolve()
    if resolved != base and base not in resolved.parents:
        raise SkillHubError(
            SkillHubErrorCategory.DOWNLOAD_FAILED,
            f"落点越出材料根目录，已拒绝：片段数={len(segments)}",
        )
    return resolved


def sha256_of_file(path: Path) -> str:
    """按块计算文件摘要。"""
    digest = hashlib.sha256()
    try:
        with path.open("rb") as handle:
            while True:
                block = handle.read(_CHUNK)
                if not block:
                    break
                digest.update(block)
    except OSError as exc:
        raise SkillHubError(
            SkillHubErrorCategory.CHECKSUM_MISMATCH, f"摘要计算失败：材料={path.name}"
        ) from exc
    return digest.hexdigest()


def digest_excerpt(value: str) -> str:
    """摘要的日志投影：**只打首尾片段**。

    摘要本身不敏感，但核对失败时打两个完整摘要没有诊断价值——运维无从比对。
    首尾片段足以区分「确实不同」与「计算出错」（§9.1 的禁入表末行）。
    """
    if not value or len(value) < 8:
        return "***"
    return f"{value[:4]}...{value[-4:]}"


def extract_archive_atomically(archive: Path, destination: Path, *, max_bytes: int) -> None:
    """解压到同目录下的临时目录，成功后**原子改名**为最终材料目录。

    参数 archive：已通过摘要核对的压缩包。
    参数 destination：最终材料目录；已存在时被整目录替换（覆盖而非合并）。
    参数 max_bytes：解压后累计写入的字节上限；超过即中止并判为下载失败。
    抛出：条目逃逸、超出体积上限、压缩包损坏、写盘失败——一律下载失败分类。

    **覆盖而不做差异比较**：比较需要先解压到临时位置再逐文件比对，代价高于直接覆盖，
    而两次内容同摘要时结果相同（§4.1.3 的重复到达表）。
    """
    parent = destination.parent
    parent.mkdir(parents=True, exist_ok=True)
    staging = parent / f"{STAGING_PREFIX}{uuid.uuid4().hex[:12]}"

    try:
        _extract_into(archive, staging, max_bytes=max_bytes)
    # **`SkillHubError` 不必单列一支**：它继承 `RuntimeError`，与下面这支捕的
    # `(OSError, zipfile.BadZipFile)` 没有交集，会原样上抛。
    # 两条路径都**不清理 staging**：残留只占磁盘且带前缀认得出来，
    # 清理反而会把失败现场抹掉。
    except (OSError, zipfile.BadZipFile) as exc:
        raise SkillHubError(
            SkillHubErrorCategory.DOWNLOAD_FAILED, f"解压失败：包={archive.name}"
        ) from exc

    # 改名前先挪走旧目录：`Path.rename` 在目标是非空目录时会失败，
    # 而「先删旧再改名」中间有一个最终目录不存在的窗口——但那个窗口里目录**不存在**，
    # 扫描扫不到半成品，比留下一个内容混合的目录安全。
    if destination.exists():
        shutil.rmtree(destination, ignore_errors=True)
    staging.rename(destination)


def _extract_into(archive: Path, target: Path, *, max_bytes: int) -> None:
    """把压缩包逐条目写进目标目录，边写边核对落点与累计体积。"""
    target.mkdir(parents=True, exist_ok=True)
    base = target.resolve()
    written = 0
    with zipfile.ZipFile(archive) as bundle:
        for entry in bundle.infolist():
            dest = _entry_destination(base, entry.filename)
            if entry.is_dir():
                dest.mkdir(parents=True, exist_ok=True)
                continue
            dest.parent.mkdir(parents=True, exist_ok=True)
            with bundle.open(entry) as source, dest.open("wb") as sink:
                while True:
                    block = source.read(_CHUNK)
                    if not block:
                        break
                    written += len(block)
                    if max_bytes and written > max_bytes:
                        # **边写边判，不看声明的解压后大小**：声明值由压缩包自己给出，
                        # 构造包可以声明一个小数字。累计实际写入的字节数才是事实。
                        raise SkillHubError(
                            SkillHubErrorCategory.DOWNLOAD_FAILED,
                            f"解压体积超出上限，已中止：上限={max_bytes} 字节",
                        )
                    sink.write(block)


def _entry_destination(base: Path, name: str) -> Path:
    """算出一个压缩包条目的落点，并校验它位于目标目录之下。

    **绝对路径条目要单独挡**：它不含跨目录片段，只判 `..` 的实现会放它过去。
    """
    # **拆成具名判定而不是压在一行**：四个条件挤在 `if` 里被判 G.CTL.03，
    # 而这四个条件缺一不可（绝对路径有三种写法，加上空名）。
    def _is_absolute_entry(entry: str) -> bool:
        """条目名是不是绝对路径——三种写法加空名，缺一都能绕过去。"""
        if not entry:
            return True
        return entry.startswith(("/", "\\")) or ":" in entry[:2]

    if _is_absolute_entry(name):
        raise SkillHubError(
            SkillHubErrorCategory.DOWNLOAD_FAILED, "压缩包条目名是绝对路径，已拒绝整包"
        )
    dest = (base / name).resolve()
    if dest != base and base not in dest.parents:
        raise SkillHubError(
            SkillHubErrorCategory.DOWNLOAD_FAILED, "压缩包条目落点越出目标目录，已拒绝整包"
        )
    return dest


def verify_material_layout(path: Path) -> bool:
    """结构校验：材料目录是不是接收方能吃下的那一层。

    只判三件事，**不解析语义、不执行其中任何内容**：

    1. 目录下存在 SKILL.md（大小写两种写法都认）且可读；
    2. 该文件非空；
    3. 内容去掉首尾空白后以三个连字符开头，且第一个前置元数据块内存在以
       `description:` 起首的行。

    **第 3 条是必要的**：接收方的技能注册表在解析前置元数据失败时会**静默丢弃**该
    skill——无异常、无返回值差异。不在校验阶段拦下的话，材料会以「移交成功但实际
    没生效」的形态混过去，而计数比对那一关也认不出来（计数确实没涨，但原因不是
    同名重复）。

    **校验只做到这三条为止**：不解析元数据的其余字段、不读正文、不按内容做任何取舍。
    """
    if not path.is_dir():
        return False
    for name in ("SKILL.md", "Skill.md"):
        candidate = path / name
        if not candidate.is_file():
            continue
        try:
            content = candidate.read_text(encoding="utf-8", errors="replace")
        except OSError:
            _logger.warning("材料校验失败，SKILL.md 读不出来：材料=%s", path.name)
            return False
        if not content.strip():
            _logger.warning("材料校验失败，SKILL.md 为空：材料=%s", path.name)
            return False
        if not has_front_matter(content):
            _logger.warning("材料校验失败，缺前置元数据或 description：材料=%s", path.name)
            return False
        return True
    _logger.warning("材料校验失败，目录下没有 SKILL.md：材料=%s", path.name)
    return False


def has_front_matter(content: str) -> bool:
    """内容是否带一个含 `description:` 的前置元数据块。

    判法与接收方的解析规则同构：它按三个连字符切三段、取中间那段做元数据，
    元数据里没有 description 键即抛出。这里不真的解析元数据格式——
    那会把一个格式解析器的失配变成本实现的判断，而我们要的只是「接收方吃不吃得下」。
    """
    trimmed = content.strip()
    if not trimmed.startswith("---"):
        return False
    parts = trimmed.split("---", 2)
    if len(parts) < 2:
        return False
    return any(line.strip().startswith("description:") for line in parts[1].splitlines())


__all__ = [
    "STAGING_PREFIX",
    "digest_excerpt",
    "extract_archive_atomically",
    "has_front_matter",
    "resolve_child",
    "safe_segment",
    "sha256_of_file",
    "verify_material_layout",
]
