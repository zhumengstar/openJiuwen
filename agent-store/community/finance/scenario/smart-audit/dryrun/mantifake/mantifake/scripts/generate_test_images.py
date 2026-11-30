#!/usr/bin/env python3
"""本地生成冒烟测试样图（test_images/testcase1/）。

测试图片二进制不入 git 仓库（见 .gitignore），用本脚本本地生成。
生成的样图用于 /api/smoke_testcases 冒烟测试接口，验证检测管线可跑通。
样图为合成的票面示意图，不含任何真实票据信息。

用法:
    python scripts/generate_test_images.py

依赖: Pillow (pip install Pillow)
"""
import logging
import os
import sys
import random
from PIL import Image, ImageDraw, ImageFont

logger = logging.getLogger(__name__)

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CASE_DIR = os.path.join(ROOT, "test_images", "testcase1")
REAL_DIR = os.path.join(ROOT, "test_images", "real")
AI_DIR = os.path.join(ROOT, "test_images", "ai_sd")


def _font(size):
    """尝试加载中文字体，失败则用默认字体。"""
    for name in (
        "C:/Windows/Fonts/msyh.ttc",
        "C:/Windows/Fonts/simhei.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
    ):
        if os.path.isfile(name):
            try:
                return ImageFont.truetype(name, size)
            except Exception as exc:
                logger.debug("字体加载失败，尝试下一个候选: %s (%s)", name, exc)
    return ImageFont.load_default()


def _make_ticket(size, bg, title, fields, tampered_field=None):
    """画一张合成票面示意图。"""
    w, h = size
    img = Image.new("RGB", (w, h), bg)
    d = ImageDraw.Draw(img)
    # 边框
    d.rectangle([10, 10, w - 10, h - 10], outline=(80, 80, 80), width=2)
    # 标题
    f_title = _font(28)
    d.text((w // 2 - 80, 20), title, fill=(30, 30, 30), font=f_title)
    # 字段
    f_field = _font(20)
    f_val = _font(22)
    y = 70
    for label, value in fields:
        d.text((30, y), label, fill=(90, 90, 90), font=f_field)
        color = (200, 30, 30) if label == tampered_field else (20, 20, 20)
        d.text((180, y), value, fill=color, font=f_val)
        y += 38
    return img


def generate():
    os.makedirs(CASE_DIR, exist_ok=True)
    os.makedirs(REAL_DIR, exist_ok=True)
    os.makedirs(AI_DIR, exist_ok=True)

    fields_normal = [
        ("DEMO赛事", "DEMO_LEAGUE_N1"),
        ("场次", "2026-09-20 19:30"),
        ("场馆", "DEMO体育场"),
        ("座位", "A区3排12号"),
        ("票价", "DEMO_PRICE_001"),
    ]
    fields_tampered = [
        ("DEMO赛事", "DEMO_LEAGUE_N1"),
        ("场次", "2026-09-20 19:30"),
        ("场馆", "DEMO体育场"),
        ("座位", "A区3排99号"),
        ("票价", "DEMO_PRICE_001"),
    ]

    # t0 / t4: 正常票
    _make_ticket((1190, 793), (252, 252, 252), "DEMO 票据", fields_normal).save(
        os.path.join(CASE_DIR, "t0.jpg"), "JPEG", quality=90
    )
    _make_ticket((1190, 793), (252, 252, 252), "DEMO 票据", fields_normal).save(
        os.path.join(CASE_DIR, "t4.png"), "PNG"
    )

    # t1.1 / t1.2: 竖版正常票
    _make_ticket((828, 1080), (252, 252, 252), "DEMO 票据", fields_normal).save(
        os.path.join(CASE_DIR, "t1.1.jpg"), "JPEG", quality=90
    )
    _make_ticket((828, 1080), (252, 252, 252), "DEMO 票据", fields_normal).save(
        os.path.join(CASE_DIR, "t1.2.jpg"), "JPEG", quality=90
    )

    # t2: AI 嫌疑图（纯色渐变 + 随机噪声，模拟 AI 生成纹理）
    w, h = 1536, 1024
    img = Image.new("RGB", (w, h))
    px = img.load()
    random.seed(42)
    for x in range(w):
        for y in range(h):
            base = int(180 + 60 * (x / w))
            n = random.randint(-25, 25)
            px[x, y] = (base + n, base + n - 10, base + n + 10)
    img.save(os.path.join(CASE_DIR, "t2.png"), "PNG")

    # t5.1 / t5.2: AI 生成嫌疑 + 字段篡改
    _make_ticket((828, 621), (252, 252, 252), "DEMO 票据", fields_tampered, tampered_field="座位").save(
        os.path.join(CASE_DIR, "t5.1-AI-AI_GEN_TOOL_B.jpg"), "JPEG", quality=90
    )
    w2, h2 = 2508, 1672
    img2 = Image.new("RGB", (w2, h2), (250, 250, 250))
    d2 = ImageDraw.Draw(img2)
    d2.rectangle([10, 10, w2 - 10, h2 - 10], outline=(80, 80, 80), width=4)
    f2 = _font(48)
    d2.text((w2 // 2 - 200, 40), "DEMO AI GEN TICKET", fill=(30, 30, 30), font=f2)
    yy = 160
    for label, value in fields_tampered:
        d2.text((60, yy), label, fill=(90, 90, 90), font=_font(36))
        col = (200, 30, 30) if label == "座位" else (20, 20, 20)
        d2.text((400, yy), value, fill=col, font=_font(40))
        yy += 80
    img2.save(os.path.join(CASE_DIR, "t5.2-AI-AI_GEN_TOOL_B.png"), "PNG")

    # real / ai_sd 小样图
    Image.new("RGB", (256, 256), (240, 240, 240)).save(
        os.path.join(REAL_DIR, "sample_real_01.png"), "PNG"
    )
    Image.new("RGB", (256, 256), (200, 200, 220)).save(
        os.path.join(AI_DIR, "sample_fake_01.png"), "PNG"
    )

    logger.info(f"已生成测试样图到 {CASE_DIR}")
    logger.info("注意：expected.json 已在仓库中，描述了每张图的预期检测结果。")


if __name__ == "__main__":
    generate()
