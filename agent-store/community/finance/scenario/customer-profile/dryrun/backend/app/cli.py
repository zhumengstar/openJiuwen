"""命令行：初始化、显式 seed、重置（与启动分离）。

seed-demo 默认固定时钟（DEMO_PACK_BASE），
与模块文档一致；`--clock now` 显式相对当天模式；`--remove/--reset` 支持
`--dry-run` 预览影响清单（清理安全）。
"""

from __future__ import annotations

import argparse
import sys
from datetime import UTC, datetime

from app.db.base import get_session_factory, init_db


def _emit(text: object, *, err: bool = False) -> None:
    """输出一行文本（命令行输出契约，不经 print 内置）。"""
    (sys.stderr if err else sys.stdout).write(f"{text}\n")


def main() -> None:
    parser = argparse.ArgumentParser(prog="cdp")
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("init", help="按基线 metadata 建表")
    p_seed = sub.add_parser("seed", help="写入显式合成演示数据")
    p_seed.add_argument("--reset", action="store_true", help="先清空再写入")
    p_demo = sub.add_parser("seed-demo", help="装载版本化演示样本包（四组价值场景，合成数据）")
    p_demo.add_argument("--reset", action="store_true", help="先清除本包旧样本再装载")
    p_demo.add_argument("--remove", action="store_true", help="仅清除演示样本包")
    p_demo.add_argument(
        "--dry-run",
        action="store_true",
        help="只预览清除影响清单，不删除（配合 --remove/--reset）",
    )
    p_demo.add_argument(
        "--clock",
        choices=["fixed", "now"],
        default="fixed",
        help="fixed=固定版本时钟（默认，可复现）；now=相对当天（现场演示）",
    )
    sub.add_parser("verify-audit", help="校验审计哈希链")
    args = parser.parse_args()

    if args.cmd == "init":
        init_db()
        _emit("schema initialized")
        return

    if args.cmd == "seed":
        from app.services.seed import seed_all

        init_db()
        session = get_session_factory()()
        try:
            result = seed_all(session, now=datetime.now(UTC), reset=args.reset)
            session.commit()
            _emit(f"seed: {result}")
        finally:
            session.close()
        return

    if args.cmd == "verify-audit":
        from app.services.audit import verify_chain

        session = get_session_factory()()
        try:
            _emit(verify_chain(session))
        finally:
            session.close()
        return

    if args.cmd == "seed-demo":
        from app.services.demo_pack import DEMO_PACK_BASE, remove_demo_pack, seed_demo_pack

        session = get_session_factory()()
        try:
            if args.remove or args.dry_run:
                # remove/--reset --dry-run 与单独 --dry-run 均为只读
                # 预览（reset 的 dry-run 不执行 remove+装载）
                result = remove_demo_pack(session, dry_run=True)
            elif args.reset:
                result = seed_demo_pack(session, now=DEMO_PACK_BASE, reset=True, clock_mode="fixed")
            else:
                now = datetime.now(UTC) if args.clock == "now" else DEMO_PACK_BASE
                result = seed_demo_pack(session, now=now, reset=args.reset, clock_mode=args.clock)
            session.commit()
            _emit(f"seed-demo: {result}")
        finally:
            session.close()
        return


if __name__ == "__main__":
    main()
