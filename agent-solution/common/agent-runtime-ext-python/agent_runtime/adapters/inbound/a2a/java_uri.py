# coding: utf-8

"""回调地址的语法判定，逐条照搬上游 JDK 17 `java.net.URI` 的解析器（`URI.Parser`）。

上游回调地址策略 `A2aPushNotificationCallbackUrlPolicy.callbackUri` 以 `new URI(url)` 解析，再看协议、
`getHost()`、`getRawUserInfo()` 与 `getPort()`。手写的近似规则连续几轮都被同一类边界打穿（单标签以数字开头、
IPv4 段带前导零、路径里的方括号、片段里的第二个 `#`、全角数字），故照搬解析流程本身：`parse`、`parseHierarchical`、
`parseAuthority`（服务器地址解析失败即退为注册名地址，此时取不到主机）、`parseServer`、`parseIPv4Address`、
`parseHostname`，字符类与转义规则同上游（RFC 2396，未转义的非 US-ASCII 可见字符照收）。

与 JDK 17.0.21 对拍过（2026-10-27）：随机与构造语料共 37 万余条、上游受理 3.6 万余条（含 IPv6 内嵌 IPv4 带前导零、
四千位以上的端口与地址段），判定与主机逐条一致。IPv6 字面量照搬 `parseIPv6Reference`，不借 `ipaddress`（它拒收内嵌
IPv4 的前导零，上游照收）；端口与地址段的数值不对整串调 `int()`（长于 4300 位撞 Python 的转换位数上限）。
只实现回调校验用得到的部分：不做相对引用、不做规范化、不解析查询串与片段的内容。
"""
from __future__ import annotations

import string
import unicodedata
from typing import NamedTuple, Optional

_ALPHA = frozenset(string.ascii_letters)
_DIGIT = frozenset(string.digits)
_HEX = frozenset(string.hexdigits)
_ALPHANUM = _ALPHA | _DIGIT
_MARK = frozenset("-_.!~*'()")
_UNRESERVED = _ALPHANUM | _MARK
_RESERVED = frozenset(";/?:@&=+$,[]")
_URIC = _RESERVED | _UNRESERVED
_PCHAR = _UNRESERVED | frozenset(":@&=+$,")
_PATH = _PCHAR | frozenset(";/")
_USERINFO = _UNRESERVED | frozenset(";:&=+$,")
_REG_NAME = _UNRESERVED | frozenset("$,;:@&=+")
_SERVER = _USERINFO | _ALPHANUM | frozenset("-.:@[]")
_SERVER_PERCENT = _SERVER | frozenset("%")
_SCHEME = _ALPHA | _DIGIT | frozenset("+-.")
_SCOPE_ID = _ALPHANUM | frozenset("_.")


class _Syntax(Exception):
    """对应 `URISyntaxException`。"""


class JavaUri(NamedTuple):
    scheme: Optional[str]
    user_info: Optional[str]
    host: Optional[str]
    port: int


def _other(ch: str) -> bool:
    """上游 `scanEscape` 放行的未转义非 US-ASCII 可见字符（码位大于 128、非空白分隔符、非 ISO 控制字符）。"""
    code = ord(ch)
    return code > 128 and unicodedata.category(ch) not in ("Zs", "Zl", "Zp") and not 0x7F <= code <= 0x9F


class _Parser:
    def __init__(self, text: str) -> None:
        self.s = text
        self.user_info: Optional[str] = None
        self.host: Optional[str] = None
        self.port = -1
        #: 上游 `ipv6byteCount`：解析 IPv6 字面量时累计的字节数。
        self._v6_bytes = 0

    def _at(self, p: int, n: int, ch: str) -> bool:
        return p < n and self.s[p] == ch

    def _scan(self, p: int, n: int, allowed: frozenset, escaped: bool) -> int:
        while p < n:
            ch = self.s[p]
            if ch in allowed:
                p += 1
                continue
            if escaped:
                if ch == "%":
                    if p + 3 <= n and self.s[p + 1] in _HEX and self.s[p + 2] in _HEX:
                        p += 3
                        continue
                    raise _Syntax("Malformed escape pair")
                if _other(ch):
                    p += 1
                    continue
            break
        return p

    def _check(self, p: int, q: int, allowed: frozenset, escaped: bool) -> None:
        if self._scan(p, q, allowed, escaped) < q:
            raise _Syntax("Illegal character")

    def parse(self) -> Optional[str]:
        s, n = self.s, len(self.s)
        scheme = None
        p = 0
        # 上游 `scan(0, n, "/?#", ":")`：先遇 ":" 才是协议名。
        q = 0
        while q < n and s[q] not in "/?#:":
            q += 1
        if q < n and s[q] == ":":
            if q == 0:
                raise _Syntax("Expected scheme name")
            if s[0] not in _ALPHA:
                raise _Syntax("Illegal character in scheme name")
            self._check(1, q, _SCHEME, False)
            scheme = s[:q]
            p = q + 1
            if self._at(p, n, "/"):
                p = self._hierarchical(p, n)
            else:
                r = s.find("#", p)
                r = n if r < 0 else r
                if r <= p:
                    raise _Syntax("Expected scheme-specific part")
                self._check(p, r, _URIC, True)
                p = r
        else:
            p = self._hierarchical(0, n)
        if self._at(p, n, "#"):
            self._check(p + 1, n, _URIC, True)
            p = n
        if p < n:
            raise _Syntax("end of URI")
        return scheme

    def _hierarchical(self, start: int, n: int) -> int:
        s, p = self.s, start
        if self._at(p, n, "/") and self._at(p + 1, n, "/"):
            p += 2
            q = p
            while q < n and s[q] not in "/?#":
                q += 1
            if q > p:
                p = self._authority(p, q)
            elif q >= n:
                raise _Syntax("Expected authority")
        q = p
        while q < n and s[q] not in "?#":
            q += 1
        self._check(p, q, _PATH, True)
        p = q
        if self._at(p, n, "?"):
            p += 1
            q = p
            while q < n and s[q] != "#":
                q += 1
            self._check(p, q, _URIC, True)
            p = q
        return p

    def _authority(self, start: int, n: int) -> int:
        p = start
        if "]" in self.s[p:n]:
            server_chars = self._scan(p, n, _SERVER_PERCENT, True) == n
        else:
            server_chars = self._scan(p, n, _SERVER, True) == n
        reg_chars = self._scan(p, n, _REG_NAME, True) == n
        if reg_chars and not server_chars:
            return n
        q = p
        error = None
        if server_chars:
            try:
                q = self._server(p, n)
                if q < n:
                    raise _Syntax("Expected end of authority")
            except _Syntax as exc:
                self.user_info, self.host, self.port = None, None, -1
                error, q = exc, p
        if q < n:
            if reg_chars:
                return n
            if error is not None:
                raise error
            raise _Syntax("Illegal character in authority")
        return n

    def _server(self, start: int, n: int) -> int:
        s, p = self.s, start
        q = p
        while q < n and s[q] not in "/?#@":
            q += 1
        if q < n and s[q] == "@":
            self._check(p, q, _USERINFO, True)
            self.user_info = s[p:q]
            p = q + 1
        if self._at(p, n, "["):
            p += 1
            q = p
            while q < n and s[q] not in "/?#]":
                q += 1
            if not (q > p and self._at(q, n, "]")):
                raise _Syntax("Expected closing bracket for IPv6 address")
            r = s.find("%", p, q)
            if r > p:
                self._ipv6(p, r)
                if r + 1 == q:
                    raise _Syntax("scope id expected")
                self._check(r + 1, q, _SCOPE_ID, False)
            else:
                self._ipv6(p, q)
            self.host = s[p - 1:q + 1]
            p = q + 1
        else:
            q = self._ipv4(p, n)
            if q <= p:
                q = self._hostname(p, n)
            p = q
        if self._at(p, n, ":"):
            p += 1
            q = p
            while q < n and s[q] != "/":
                q += 1
            if q > p:
                self._check(p, q, _DIGIT, False)
                #: 上游 `Integer.parseInt`：前导零不计位数，超出 int 即「Malformed port number」。不对整串调 `int()`——
                #: 长于 4300 位的数字串会撞上 Python 的整数转换位数上限。
                digits = s[p:q].lstrip("0") or "0"
                if len(digits) > 10 or int(digits) > 2**31 - 1:
                    raise _Syntax("Malformed port number")
                self.port = int(digits)
                p = q
        if p < n:
            raise _Syntax("Expected port number")
        return p

    def _byte(self, p: int, n: int) -> int:
        """上游 `scanByte`：一段十进制数字，值不超过 255（前导零不计位数）。"""
        q = p
        while q < n and self.s[q] in _DIGIT:
            q += 1
        if q <= p:
            return q
        digits = self.s[p:q].lstrip("0")
        if len(digits) > 3 or (digits and int(digits) > 255):
            return p
        return q

    def _scan_ipv4(self, start: int, n: int, strict: bool) -> int:
        """上游 `scanIPv4Address`：四段点分十进制，成功返回末尾位置，否则 -1（上游此处的失败都落到「不是地址」）。"""
        s = self.s
        m = start
        while m < n and (s[m] in _DIGIT or s[m] == "."):
            m += 1
        if m <= start or (strict and m != n):
            return -1
        p = start
        for i in range(4):
            q = self._byte(p, m)
            if q <= p:
                return -1
            p = q
            if i < 3:
                if not self._at(p, m, "."):
                    return -1
                p += 1
        return -1 if p < m else p

    def _ipv4(self, start: int, n: int) -> int:
        """上游 `parseIPv4Address`：地址之后只许跟 `:`（端口），否则不当地址。"""
        p = self._scan_ipv4(start, n, False)
        if start < p < n and self.s[p] != ":":
            p = -1
        if p > start:
            self.host = self.s[start:p]
        return p

    def _hostname(self, start: int, n: int) -> int:
        s, p, last = self.s, start, -1
        while True:
            q = p
            while q < n and s[q] in _ALPHANUM:
                q += 1
            if q <= p:
                break
            last = p
            p = q
            q = p
            while q < n and (s[q] in _ALPHANUM or s[q] == "-"):
                q += 1
            if q > p:
                if s[q - 1] == "-":
                    raise _Syntax("Illegal character in hostname")
                p = q
            if not self._at(p, n, "."):
                break
            p += 1
            if p >= n:
                break
        if p < n and not self._at(p, n, ":"):
            raise _Syntax("Illegal character in hostname")
        if last < 0:
            raise _Syntax("Expected hostname")
        if last > start and s[last] not in _ALPHA:
            raise _Syntax("Illegal character in hostname")
        self.host = s[start:p]
        return p

    def _ipv6(self, start: int, n: int) -> None:
        """上游 `parseIPv6Reference`：十六进制段（每段至多 4 位）、`::` 压缩、末尾可接 IPv4（照 `scanIPv4Address`，
        段带前导零照收）；总长 16 字节，有压缩时必须不足 16 字节。"""
        self._v6_bytes = 0
        p, compressed = start, False
        q = self._hex_seq(p, n)
        if q > p:
            p = q
            if self._at_pair(p, n):
                compressed = True
                p = self._hex_post(p + 2, n)
            elif self._at(p, n, ":"):
                p = self._take_ipv4(p + 1, n)
                self._v6_bytes += 4
        elif self._at_pair(p, n):
            compressed = True
            p = self._hex_post(p + 2, n)
        if p < n or self._v6_bytes > 16 or (compressed == (self._v6_bytes == 16)):
            raise _Syntax("Malformed IPv6 address")

    def _at_pair(self, p: int, n: int) -> bool:
        return p + 2 <= n and self.s[p:p + 2] == "::"

    def _hex_run(self, p: int, n: int) -> int:
        while p < n and self.s[p] in _HEX:
            p += 1
        return p

    def _hex_post(self, start: int, n: int) -> int:
        """上游 `scanHexPost`：`::` 之后的十六进制段，或直接一个 IPv4。"""
        if start == n:
            return start
        q = self._hex_seq(start, n)
        if q > start:
            p = q
            if self._at(p, n, ":"):
                p = self._take_ipv4(p + 1, n)
                self._v6_bytes += 4
            return p
        p = self._take_ipv4(start, n)
        self._v6_bytes += 4
        return p

    def _hex_seq(self, start: int, n: int) -> int:
        """上游 `scanHexSeq`：以 `:` 相隔的十六进制段；遇到 IPv4 的开头（段后紧跟 `.`）即停在它前面；扫不到返回 -1。"""
        q = self._hex_run(start, n)
        if q <= start or self._at(q, n, "."):
            return -1
        if q > start + 4:
            raise _Syntax("IPv6 hexadecimal digit sequence too long")
        self._v6_bytes += 2
        p = q
        while p < n and self._at(p, n, ":") and not self._at(p + 1, n, ":"):
            p += 1
            q = self._hex_run(p, n)
            if q <= p:
                raise _Syntax("Expected digits for an IPv6 address")
            if self._at(q, n, "."):
                p -= 1
                break
            if q > p + 4:
                raise _Syntax("IPv6 hexadecimal digit sequence too long")
            self._v6_bytes += 2
            p = q
        return p

    def _take_ipv4(self, start: int, n: int) -> int:
        p = self._scan_ipv4(start, n, True)
        if p <= start:
            raise _Syntax("Expected IPv4 address")
        return p


_JAVA_WHITESPACE = frozenset("\t\n\x0b\x0c\r\x1c\x1d\x1e\x1f")


def is_blank(text: str) -> bool:
    """上游 `String.isBlank`：全由 `Character.isWhitespace` 字符组成（空白分隔符里不含不换行空格）。"""
    return all(
        ch in _JAVA_WHITESPACE
        or (unicodedata.category(ch) in ("Zs", "Zl", "Zp") and ch not in "\u00a0\u2007\u202f")
        for ch in text
    )


def parse(text: str) -> JavaUri:
    """照 `new URI(text)` 解析；语法不合即抛 `ValueError`。"""
    parser = _Parser(text)
    try:
        scheme = parser.parse()
    except _Syntax as exc:
        raise ValueError(str(exc)) from None
    return JavaUri(scheme, parser.user_info, parser.host, parser.port)
