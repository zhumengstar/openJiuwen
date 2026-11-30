# coding: utf-8
"""客户端安全上下文构造（Feat-Func-043b §2.3.1/§4.2.2/§4.2.3）。

读库文件、解密口令（场景 ``tls_truststore_password`` / ``tls_keystore_password``）、
返回 httpx 用的客户端 ``ssl.SSLContext``：证书链校验恒开启（``CERT_REQUIRED``）；
主机名校验按材料 ``verify_hostname``（默认开）；设了信任库则只信任该库里的证书
（不与系统信任库合并），未设则用 httpx 的默认信任（系统信任库）；设了客户端
证书库才带客户端证书。协议范围：``enabled_protocols`` 映射为最低/最高版本
（顺序无关，§4.2.3）。

失败一律 ``OutboundSecurityError(kind="tls_material", …)``（E06/E07/E08/E20/E21）：
文案含目标标识与库位置，不含口令与底层异常文本。库文件内容与明文口令不进日志。
PKCS12 路径惰性导入可选依赖 ``cryptography``（PEM-only 目标不触发导入）。
"""

from __future__ import annotations

import contextlib
import os
import secrets
import shutil
import ssl
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterator, Optional

from agent_runtime.ports.outbound_security import (
    CredentialDecryptor,
    OutboundSecurityError,
)

__all__ = ["build_ssl_context"]

_KIND = "tls_material"

_E20_TEXT = (
    "客户端证书或私钥文件无法加载（私钥口令未配置或不正确，"
    "或文件缺少私钥或证书，或私钥与证书不配对）"
)


def _fail(code: str, target_id: str, message: str) -> OutboundSecurityError:
    return OutboundSecurityError(_KIND, code, target_id, message)


def _password(
    value: object, decryptor: Optional[CredentialDecryptor], scene: str, target_id: str, label: str
) -> str:
    """口令取值：``SecretValue`` 揭示后经解密器（可 None → 明文直通）；恒字符串。

    解密件抛任意异常 → 归 E07 ``tls_material/password_invalid``（详设 §8 E07、T16、
    部署交底⑧：场景名不被宿主解密件认得时即此形态），文案含目标与字段名，
    不含密文与明文。
    """
    raw = value.reveal() if hasattr(value, "reveal") else str(value)
    # **空白口令不进解密器**（照 Java `TlsMaterialLoader.decryptPassword`：密文为空或空白直接
    # 返回空口令；详设 §4.2.1「空白口令表示库无口令」）：真实解密器遇空串常会抛错，只配 PEM
    # 信任库、不配口令这一最常见形态会因此在启动期得到假的「口令解密失败」。
    if decryptor is None or not raw.strip():
        return raw
    try:
        plain = decryptor.decrypt(raw, scene=scene)
        # 解出 `None` 同样归空口令（照 Java）。
        return "" if plain is None else plain
    except Exception as exc:  # noqa: BLE001  解密件任意异常同归 E07（详设 T16）
        raise _fail(
            "tls_material/password_invalid",
            target_id,
            f"目标 {target_id}：{label}口令解密失败（口令错误或库内容损坏）",
        ) from exc


def _serialization():
    """惰性导入可选依赖 ``cryptography`` 的 PKCS12 读取件；缺失 → E08。"""
    try:
        from cryptography.hazmat.primitives import serialization  # noqa: PLC0415
        from cryptography.hazmat.primitives.serialization import (  # noqa: PLC0415
            pkcs12,
        )

        return serialization, pkcs12
    except ImportError as exc:
        raise _fail(
            "tls_material/dependency_missing",
            "*",
            "库类型 PKCS12 需要可选依赖 tls（安装可选依赖 tls 后重试）",
        ) from exc


def _apply_protocols(ctx: ssl.SSLContext, protocols: tuple[str, ...]) -> None:
    """协议范围映射（§4.2.3）：[1.2, 1.3] 最低 1.2 最高 1.3；[1.3] 最低最高都 1.3。"""
    has_13 = "TLSv1.3" in protocols
    ctx.minimum_version = (
        ssl.TLSVersion.TLSv1_3 if (has_13 and "TLSv1.2" not in protocols) else ssl.TLSVersion.TLSv1_2
    )
    ctx.maximum_version = ssl.TLSVersion.TLSv1_3 if has_13 else ssl.TLSVersion.TLSv1_2


class _TempScope:
    """一次构造调用内的 PKCS12 临时文件作用域：0700 目录，结束即整目录删除。"""

    def __init__(self) -> None:
        self._dir: Optional[Path] = None

    def ensure(self) -> str:
        if self._dir is None:
            self._dir = Path(tempfile.mkdtemp(prefix="feat043-tls-"))
            os.chmod(self._dir, 0o700)
        return str(self._dir)

    def close(self) -> None:
        if self._dir is not None:
            shutil.rmtree(self._dir, ignore_errors=True)
            self._dir = None


@dataclass(frozen=True)
class _StoreSpec:
    """一份证书库的取用参数（两个加载器共用；参数超五项，收成一个对象）。"""

    target_id: str
    location: str
    password: str
    store_type: str
    scope: "_TempScope"


@contextlib.contextmanager
def _temp_pem(directory: str, prefix: str, payload: bytes) -> Iterator[str]:
    """把 PEM 内容落成临时文件、交出路径，退出即删（目录是本次构造的 0700 作用域，`mkstemp` 建的文件本就只属主可读写）。

    **先关句柄再交路径**：`NamedTemporaryFile` 打开期间在 Windows 上不能被再次打开，句柄没关就交给 `ssl` 读会
    `PermissionError`（Python 文档 `tempfile.NamedTemporaryFile` 一节；测试团队 2026-10-28 Windows 实测 PKCS12 加载必现）。
    3.12 才有的 `delete_on_close` 不能用：本包 `requires-python >= 3.11`。
    """
    fd, path = tempfile.mkstemp(prefix=prefix, suffix=".pem", dir=directory)
    try:
        _write_and_close(fd, payload)
        yield path
    finally:
        #: 删除写在建文件的同一个函数里、直接调 `os.unlink`（社区 CodeCheck G.FIO.04 不认经辅助函数删除，!996 实报）；
        #: 句柄已在写入时关闭；已不存在不算错。
        try:
            os.unlink(path)
        except FileNotFoundError:
            pass


def _write_and_close(fd: int, payload: bytes) -> None:
    """写入并关闭 `mkstemp` 交出的句柄；`fdopen` 本身失败时句柄归 `mkstemp` 的裸描述符，须在这里关掉
    （镜像检视 2026-10-30：`fdopen` 抛 `OSError` 后描述符一直挂着指向已删除的文件）。"""
    try:
        handle = os.fdopen(fd, "wb")
    except OSError:
        os.close(fd)
        raise
    with handle:
        handle.write(payload)


def _read_store(location: str, target_id: str, label: str) -> bytes:
    try:
        return Path(location).read_bytes()
    except OSError as exc:
        raise _fail("tls_material/store_missing", target_id, f"目标 {target_id}：{label}不存在：{location}") from exc


def _p12_load(raw: bytes, password: str, *, target_id: str, location: str, label: str):
    """PKCS12 读取：(私钥, 证书, 证书链)。

    失败归码（详设 E06/E07 与 §12.7）：错口令、无口令配错、空串、
    被改动一个字节的损坏 → ``ValueError: Invalid password or PKCS12 data`` →
    ``password_invalid``；截断与垃圾内容是另一个 ``ValueError``
    （``Could not deserialize PKCS12 data``）→ ``store_unreadable``。口令不进文案。
    沿革见台账 NAR-0408。
    """
    _serialization_mod, pkcs12 = _serialization()
    try:
        key, cert, cas = pkcs12.load_key_and_certificates(
            raw, password.encode("utf-8") or b""
        )
        return key, cert, list(cas or [])
    except ValueError as exc:
        if "Invalid password" in str(exc):
            # E07 固定文案（详设 §8）：不含口令与底层文本
            raise _fail(
                "tls_material/password_invalid",
                target_id,
                f"目标 {target_id}：口令错误或库内容损坏",
            ) from exc
        raise _fail(
            "tls_material/store_unreadable",
            target_id,
            f"目标 {target_id}：{label}无法读取：{location}",
        ) from exc
    except Exception as exc:  # noqa: BLE001  其他读取失败同归材料错误
        raise _fail(
            "tls_material/store_unreadable",
            target_id,
            f"目标 {target_id}：{label}无法读取：{location}",
        ) from exc


def _load_trust_store(ctx: ssl.SSLContext, spec: _StoreSpec) -> None:
    """信任库：PEM 直接进上下文；PKCS12 提取全部证书后落临时 PEM 再进。

    PKCS12 信任库：文件内全部证书作为受信证书；证书数为 0 → ``no_trusted_cert``；
    带私钥且证书数 > 0 → ``key_in_truststore``（整库拒绝，详设 §13 登记：cryptography 读取时
    无法把私钥条目的证书链与独立受信证书区分）。次序对齐上游：私钥而零证书
    在「私钥条目静默忽略」后即零受信证书，判 ``no_trusted_cert``（详设 §12 T23）。
    """
    if spec.store_type == "PEM":
        if not Path(spec.location).is_file():
            raise _fail("tls_material/store_missing", spec.target_id, f"目标 {spec.target_id}：信任库不存在：{spec.location}")
        try:
            ctx.load_verify_locations(cafile=spec.location)
        except ssl.SSLError as exc:
            raise _fail(
                "tls_material/store_unreadable",
                spec.target_id,
                f"目标 {spec.target_id}：信任库无法读取：{spec.location}",
            ) from exc
        return
    raw = _read_store(spec.location, spec.target_id, "信任库")
    key, cert, cas = _p12_load(raw, spec.password, target_id=spec.target_id, location=spec.location, label="信任库")
    serialization, _pkcs12 = _serialization()
    certs = ([cert] if cert is not None else []) + list(cas or [])
    # 次序对齐上游（详设 §12 T23、§4.2.3）：上游对私钥条目静默忽略，
    # 私钥而零证书即「无受信证书」；私钥且证书数 > 0 才判 key_in_truststore（整库拒绝，
    # cryptography 读取时无法把私钥条目的证书链与独立受信证书区分）。沿革见台账 NAR-0409。
    if not certs:
        raise _fail("tls_material/no_trusted_cert", spec.target_id, f"目标 {spec.target_id}：信任库无受信证书：{spec.location}")
    if key is not None:
        raise _fail("tls_material/key_in_truststore", spec.target_id, f"目标 {spec.target_id}：信任库含私钥：{spec.location}")
    payload = b"".join(c.public_bytes(serialization.Encoding.PEM) for c in certs)
    # 临时 PEM 退出 with 即删，不落无人回收的临时文件（见 `_temp_pem`）
    with _temp_pem(spec.scope.ensure(), "feat043-trust-", payload) as path:
        try:
            ctx.load_verify_locations(cafile=path)
        except ssl.SSLError as exc:
            raise _fail(
                "tls_material/store_unreadable",
                spec.target_id,
                f"目标 {spec.target_id}：信任库无法读取：{spec.location}",
            ) from exc


def _load_client_cert(ctx: ssl.SSLContext, spec: _StoreSpec) -> None:
    """客户端证书库：PEM 按路径直接加载；PKCS12 提取后重加密落临时 PEM 再加载。

    PEM 不产生临时文件；PKCS12 以一次性随机口令重加密落临时 PEM（0600），加载后立即删除。

    口令一律以字符串传 ``load_cert_chain``（没配传空串，绝不传 ``None``——详设 §4.2.3：
    None 会让标准库阻塞在终端提示或抛无关 OSError）。落盘窗口只有加密后的私钥，不落明文。
    加载失败统一转 E20 ``pem_load_failed``（前几种原因在 Python 3.12 里是同一个 ``ssl.SSLError``，
    无法再分，文案列出全部可能原因）。沿革见台账 NAR-0410。
    """
    if spec.store_type == "PEM":
        #: 文件不在归 E06「库不存在」，与信任库 PEM 一支同口径；不判时 `load_cert_chain` 抛的 `FileNotFoundError`
        #: 不是 `ssl.SSLError`，会越过下面的归码穿出装配（全量检视 2026-10-27 实测）。
        if not Path(spec.location).is_file():
            raise _fail(
                "tls_material/store_missing", spec.target_id, f"目标 {spec.target_id}：客户端证书库不存在：{spec.location}"
            )
        try:
            ctx.load_cert_chain(certfile=spec.location, password=spec.password)
        except ssl.SSLError as exc:
            raise _fail("tls_material/pem_load_failed", spec.target_id, _E20_TEXT) from exc
        return
    raw = _read_store(spec.location, spec.target_id, "客户端证书库")
    key, cert, cas = _p12_load(raw, spec.password, target_id=spec.target_id, location=spec.location, label="客户端证书库")
    if key is None:
        raise _fail("tls_material/no_private_key", spec.target_id, f"目标 {spec.target_id}：客户端证书库不含私钥：{spec.location}")
    if cert is None:
        raise _fail("tls_material/pem_load_failed", spec.target_id, _E20_TEXT)
    serialization, _pkcs12 = _serialization()
    one_time = ("feat043-" + secrets.token_hex(16)).encode("utf-8")
    parts = [cert.public_bytes(serialization.Encoding.PEM)]  # 叶证书在前（OpenSSL 取首个证书为叶）
    parts += [c.public_bytes(serialization.Encoding.PEM) for c in (cas or [])]
    parts.append(
        key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.BestAvailableEncryption(one_time),
        )
    )
    # 叶证书在前、链在后、加密私钥最后（详设 §4.2.3；叶在后时 OpenSSL 误认首证为叶，报不配对）。
    # 沿革见台账 NAR-0411。
    with _temp_pem(spec.scope.ensure(), "feat043-client-", b"".join(parts)) as path:
        try:
            ctx.load_cert_chain(certfile=path, password=one_time.decode("utf-8"))
        except ssl.SSLError as exc:
            raise _fail("tls_material/pem_load_failed", spec.target_id, _E20_TEXT) from exc


def build_ssl_context(
    target_id: str, material, decryptor: Optional[CredentialDecryptor] = None
) -> ssl.SSLContext:
    """构造客户端安全上下文（§2.3.1）。重复调用得到互不相干的上下文。

    信任两态（§4.2.3「设了信任库则只信该库里的证书，不与系统信任库合并；
    未设则用默认信任」）：设了**信任库** → ``ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)``
    （自身即 ``CERT_REQUIRED`` 且 ``check_hostname=True``，不带默认 CA）＋只 load 库；
    未设 → ``ssl.create_default_context()``（系统信任库）。只配客户端证书库、
    不配信任库时信任面仍是系统默认。不在 ``create_default_context`` 上换库：它无条件并入系统 CA，
    其上的 ``load_verify_locations`` 是并入不是替换。主机名校验两态都按材料的 ``verify_hostname``。
    沿革见台账 NAR-0412。
    """
    trust_location = str(material.trust_store_location or "").strip()
    key_location = str(material.key_store_location or "").strip()
    has_store = bool(trust_location or key_location)
    if trust_location:
        # CERT_REQUIRED 恒开：TLS_CLIENT 默认即证书链校验＋主机名校验，不带默认 CA
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    else:
        # 信任面用系统默认（含只配客户端证书库的情形）
        ctx = ssl.create_default_context()
    ctx.check_hostname = bool(getattr(material, "verify_hostname", True))
    _apply_protocols(ctx, tuple(material.enabled_protocols))

    trust_type = str(material.trust_store_type or "").strip().upper()
    key_type = str(material.key_store_type or "").strip().upper()

    if not has_store:
        # 无库：默认信任（系统信任库），主机名校验按 verify_hostname
        return ctx

    for value in (trust_type, key_type):
        if value and value not in ("PEM", "PKCS12"):
            # 取值检查在 resolve_tls_material 已做（E05）；此处兜底同文案
            raise _fail(
                "tls_config/store_type_unsupported",
                target_id,
                f"目标 {target_id}：库类型 {value} 不支持，可用 PKCS12 或 PEM",
            )

    trust_password = _password(
        material.trust_store_password, decryptor, "tls_truststore_password", target_id, "信任库"
    )
    key_password = _password(
        material.key_store_password, decryptor, "tls_keystore_password", target_id, "客户端证书库"
    )

    scope = _TempScope()
    try:
        if trust_location:
            _load_trust_store(
                ctx,
                _StoreSpec(target_id, trust_location, trust_password, trust_type or "PKCS12", scope),
            )
        if key_location:
            _load_client_cert(
                ctx,
                _StoreSpec(target_id, key_location, key_password, key_type or "PKCS12", scope),
            )
    finally:
        scope.close()
    return ctx
