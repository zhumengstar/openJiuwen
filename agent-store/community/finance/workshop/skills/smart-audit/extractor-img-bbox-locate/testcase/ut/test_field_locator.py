# Copyright (c) 2026 openJiuwen Community.
# Licensed under the MIT License. See LICENSE in the project root for license information.
"""
图像字段边界框定位器 单元测试

覆盖：
- 纯函数：_format_field_value / _build_single_prompt / _build_batch_prompt
        parse_bbox_dict / parse_single_bbox
- FieldLocator：__init__ / locate_field / locate_all_fields / validate_field_location
- VLClient：__init__ / parse_model_response / call_vision_model (重试与错误)
- 坐标系统与千分制校验
"""

import base64
import io
import json
from unittest.mock import AsyncMock, MagicMock, patch

import pytest

# conftest.py 已将 scripts 目录加入 sys.path
from field_locator import (
    FieldLocator,
    _build_batch_prompt,
    _build_single_prompt,
    _format_field_value,
    parse_bbox_dict,
    parse_single_bbox,
)
from vl_client import VLClient


# ============================================================
# 辅助：生成真实 base64 图片（供 _process_single_page / validate_field_location 用）
# ============================================================
def _make_image_b64(width=200, height=100):
    """生成一张真实 JPEG 图片的 base64 字符串"""
    from PIL import Image

    img = Image.new("RGB", (width, height), color=(255, 255, 255))
    buf = io.BytesIO()
    img.save(buf, format="JPEG")
    return base64.b64encode(buf.getvalue()).decode()


# ============================================================
# 1. _format_field_value 纯函数
# ============================================================
class TestFormatFieldValue:
    @staticmethod
    def test_plain_string_unchanged():
        """普通字符串原样返回"""
        assert _format_field_value("客户A") == "客户A"

    @staticmethod
    def test_json_dict_flattened():
        """JSON dict 展平为值列表"""
        val = json.dumps({"name": "客户A", "amount": "100"}, ensure_ascii=False)
        result = _format_field_value(val)
        assert "客户A" in result
        assert "100" in result

    @staticmethod
    def test_json_list_flattened():
        """JSON list 展平为元素列表"""
        val = json.dumps(["item1", "item2"], ensure_ascii=False)
        result = _format_field_value(val)
        assert "item1" in result
        assert "item2" in result

    @staticmethod
    def test_empty_string():
        """空字符串原样返回"""
        assert _format_field_value("") == ""


# ============================================================
# 2. _build_single_prompt / _build_batch_prompt
# ============================================================
class TestBuildPrompt:
    @staticmethod
    def test_build_single_prompt_contains_field():
        """单字段 prompt 包含字段名与值"""
        prompt = _build_single_prompt("收款人", "客户A")
        assert "收款人" in prompt
        assert "客户A" in prompt
        assert "千分制" in prompt

    @staticmethod
    def test_build_single_prompt_formats_json_value():
        """单字段 prompt 对 JSON 值做展平"""
        val = json.dumps({"name": "客户B"}, ensure_ascii=False)
        prompt = _build_single_prompt("收款人", val)
        assert "客户B" in prompt

    @staticmethod
    def test_build_batch_prompt_contains_all_fields():
        """批量 prompt 包含所有字段"""
        fields = {"收款人": "客户A", "金额": "10000.00"}
        prompt = _build_batch_prompt(fields)
        assert "收款人" in prompt
        assert "金额" in prompt
        assert "客户A" in prompt
        assert "10000.00" in prompt
        assert "千分制" in prompt

    @staticmethod
    def test_build_batch_prompt_empty_fields():
        """空字段映射生成空字段区"""
        prompt = _build_batch_prompt({})
        assert "千分制" in prompt  # 模板骨架仍在


# ============================================================
# 3. parse_bbox_dict 多格式解析
# ============================================================
class TestParseBboxDict:
    @staticmethod
    def test_direct_format():
        """直接格式 {"字段": [x1,y1,x2,y2]}"""
        text = json.dumps({"收款人": [10, 20, 30, 40]}, ensure_ascii=False)
        result = parse_bbox_dict(text)
        assert result == {"收款人": [10, 20, 30, 40]}

    @staticmethod
    def test_nested_bbox_format():
        """嵌套 bbox 格式 {"字段": {"bbox": [...]}}"""
        text = json.dumps({"收款人": {"bbox": [10, 20, 30, 40]}}, ensure_ascii=False)
        result = parse_bbox_dict(text)
        assert result == {"收款人": [10, 20, 30, 40]}

    @staticmethod
    def test_bbox_2d_format():
        """bbox_2d 格式"""
        text = json.dumps({"收款人": {"bbox_2d": [10, 20, 30, 40]}}, ensure_ascii=False)
        result = parse_bbox_dict(text)
        assert result == {"收款人": [10, 20, 30, 40]}

    @staticmethod
    def test_markdown_wrapped():
        """markdown ```json 包裹"""
        text = '```json\n{"收款人": [10, 20, 30, 40]}\n```'
        result = parse_bbox_dict(text)
        assert result == {"收款人": [10, 20, 30, 40]}

    @staticmethod
    def test_text_with_embedded_json():
        """文本中嵌入 JSON（正则回退）"""
        text = '结果如下：{"收款人": [10, 20, 30, 40]} 完毕'
        result = parse_bbox_dict(text)
        assert result == {"收款人": [10, 20, 30, 40]}

    @staticmethod
    def test_expected_keys_prefix_match():
        """expected_keys 前缀匹配"""
        text = json.dumps({"收款人_1": [10, 20, 30, 40]}, ensure_ascii=False)
        result = parse_bbox_dict(text, expected_keys={"收款人"})
        assert "收款人" in result
        assert result["收款人"] == [10, 20, 30, 40]

    @staticmethod
    def test_invalid_text_returns_empty():
        """无法解析的文本返回空 dict"""
        assert parse_bbox_dict("not a json at all") == {}

    @staticmethod
    def test_wrong_length_skipped():
        """长度不为 4 的坐标被跳过"""
        text = json.dumps({"收款人": [10, 20, 30]}, ensure_ascii=False)
        result = parse_bbox_dict(text)
        assert result == {}

    @staticmethod
    def test_coords_cast_to_int():
        """坐标强制转 int"""
        text = json.dumps({"收款人": ["10", "20", "30", "40"]}, ensure_ascii=False)
        result = parse_bbox_dict(text)
        assert result == {"收款人": [10, 20, 30, 40]}
        assert all(isinstance(v, int) for v in result["收款人"])


# ============================================================
# 4. parse_single_bbox 多格式解析
# ============================================================
class TestParseSingleBbox:
    @staticmethod
    def test_direct_bbox_key():
        """{"bbox": [...]} 格式"""
        text = json.dumps({"bbox": [10, 20, 30, 40]})
        assert parse_single_bbox(text) == [10, 20, 30, 40]

    @staticmethod
    def test_bbox_2d_key():
        """{"bbox_2d": [...]} 格式"""
        text = json.dumps({"bbox_2d": [10, 20, 30, 40]})
        assert parse_single_bbox(text) == [10, 20, 30, 40]

    @staticmethod
    def test_direct_array():
        """直接数组 [x1,y1,x2,y2]"""
        text = json.dumps([10, 20, 30, 40])
        assert parse_single_bbox(text) == [10, 20, 30, 40]

    @staticmethod
    def test_markdown_wrapped():
        """markdown 包裹"""
        text = '```json\n{"bbox": [10, 20, 30, 40]}\n```'
        assert parse_single_bbox(text) == [10, 20, 30, 40]

    @staticmethod
    def test_regex_fallback():
        """正则回退提取"""
        text = '响应：{"bbox": [11, 22, 33, 44]} 结束'
        assert parse_single_bbox(text) == [11, 22, 33, 44]

    @staticmethod
    def test_invalid_returns_none():
        """无法解析返回 None"""
        assert parse_single_bbox("nothing here") is None

    @staticmethod
    def test_wrong_length_returns_none():
        """长度不为 4 返回 None"""
        assert parse_single_bbox(json.dumps({"bbox": [10, 20, 30]})) is None


# ============================================================
# 5. VLClient
# ============================================================
class TestVLClient:
    @staticmethod
    def test_init_stores_params():
        """初始化存储参数，base_url 去尾斜杠"""
        client = VLClient(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"),
            base_url="__YOUR_BASE_URL__/",
            timeout=60,
            max_retries=2,
        )
        assert client.api_key == "__YOUR_API_KEY__"
        assert client.base_url == "__YOUR_BASE_URL__"
        assert client.timeout == 60
        assert client.max_retries == 2

    @staticmethod
    def test_init_defaults():
        """默认值"""
        client = VLClient(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        assert client.base_url == "__YOUR_BASE_URL__"
        assert client.timeout == 180
        assert client.max_retries == 3

    @staticmethod
    def test_parse_model_response():
        """解析响应提取 content"""
        client = VLClient(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        resp = {"choices": [{"message": {"content": "hello"}}]}
        assert client.parse_model_response(resp) == "hello"

    @staticmethod
    def test_parse_model_response_missing_choices_raises():
        """缺 choices 字段抛异常"""
        client = VLClient(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        with pytest.raises((KeyError, IndexError)):
            client.parse_model_response({})

    @pytest.mark.asyncio
    async def test_call_vision_model_success(self):
        """成功调用返回 JSON（mock aiohttp）"""
        client = VLClient(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), base_url="__YOUR_BASE_URL__", max_retries=1
        )

        mock_resp = MagicMock()
        mock_resp.status = 200
        mock_resp.json = AsyncMock(return_value={"choices": [{"message": {"content": "ok"}}]})

        mock_ctx = AsyncMock()
        mock_ctx.__aenter__.return_value = mock_resp
        mock_ctx.__aexit__.return_value = None

        mock_session = MagicMock()
        mock_session.post.return_value = mock_ctx
        mock_session.__aenter__.return_value = mock_session
        mock_session.__aexit__.return_value = None

        with patch("vl_client.aiohttp.ClientSession", return_value=mock_session):
            result = await client.call_vision_model(model="test-model", image_base64="abc", prompt="p")
        assert result["choices"][0]["message"]["content"] == "ok"

    @pytest.mark.asyncio
    async def test_call_vision_model_client_error_no_retry(self):
        """4xx 客户端错误不重试，直接抛出"""
        client = VLClient(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), base_url="__YOUR_BASE_URL__", max_retries=3
        )

        mock_resp = MagicMock()
        mock_resp.status = 400
        mock_resp.text = AsyncMock(return_value="bad request")

        mock_ctx = AsyncMock()
        mock_ctx.__aenter__.return_value = mock_resp
        mock_ctx.__aexit__.return_value = None

        mock_session = MagicMock()
        mock_session.post.return_value = mock_ctx
        mock_session.__aenter__.return_value = mock_session
        mock_session.__aexit__.return_value = None

        with patch("vl_client.aiohttp.ClientSession", return_value=mock_session):
            with pytest.raises(Exception) as exc:
                await client.call_vision_model(model="test-model", image_base64="abc", prompt="p")
        assert "不可重试" in str(exc.value)


# ============================================================
# 6. FieldLocator 初始化
# ============================================================
class TestFieldLocatorInit:
    @staticmethod
    def test_init_creates_client_and_stores_model():
        """初始化创建 VLClient 并存储模型配置"""
        locator = FieldLocator(
            api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"), model="test-model", max_concurrent=4
        )
        assert isinstance(locator.client, VLClient)
        assert locator.model == "test-model"
        assert locator.max_concurrent == 4

    @staticmethod
    def test_init_defaults():
        """默认值"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        assert locator.model == "Qwen/Qwen3-VL-8B-Instruct"
        assert locator.max_concurrent == 2


# ============================================================
# 7. FieldLocator.locate_field（Mock VLClient）
# ============================================================
class TestLocateField:
    @pytest.mark.asyncio
    async def test_locate_field_success(self):
        """成功定位返回 bbox"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        locator.client.call_vision_model = AsyncMock(
            return_value={"choices": [{"message": {"content": '{"bbox": [10, 20, 30, 40]}'}}]}
        )
        locator.client.parse_model_response = MagicMock(return_value='{"bbox": [10, 20, 30, 40]}')

        result = await locator.locate_field("data:image/jpeg;base64,abc", "收款人", "客户A")

        assert result.success is True
        assert result.bbox == [10, 20, 30, 40]
        assert result.processing_time_ms >= 0

    @pytest.mark.asyncio
    async def test_locate_field_strips_data_uri_prefix(self):
        """data:image 前缀被剥离后再传给 client"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        locator.client.call_vision_model = AsyncMock(
            return_value={"choices": [{"message": {"content": '{"bbox": [1,2,3,4]}'}}]}
        )
        locator.client.parse_model_response = MagicMock(return_value='{"bbox": [1,2,3,4]}')

        await locator.locate_field("data:image/jpeg;base64,ACTUALDATA", "收款人", "客户A")

        call_kwargs = locator.client.call_vision_model.call_args.kwargs
        assert call_kwargs["image_base64"] == "ACTUALDATA"

    @pytest.mark.asyncio
    async def test_locate_field_unparseable_response(self):
        """无法解析的响应返回失败"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        locator.client.call_vision_model = AsyncMock(
            return_value={"choices": [{"message": {"content": "no bbox here"}}]}
        )
        locator.client.parse_model_response = MagicMock(return_value="no bbox here")

        result = await locator.locate_field("abc", "收款人", "客户A")

        assert result.success is False
        assert "未能" in result.error or "解析" in result.error

    @pytest.mark.asyncio
    async def test_locate_field_vl_exception(self):
        """VL 抛异常时返回失败结果而非崩溃"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        locator.client.call_vision_model = AsyncMock(side_effect=Exception("network error"))

        result = await locator.locate_field("abc", "收款人", "客户A")

        assert result.success is False
        assert "network error" in result.error


# ============================================================
# 8. FieldLocator.locate_all_fields（Mock _process_single_page）
# ============================================================
class TestLocateAllFields:
    @pytest.mark.asyncio
    async def test_empty_images_returns_error(self):
        """空图片返回错误"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        result = await locator.locate_all_fields([], {"收款人": "客户甲"})
        assert result.success is False
        assert result.error == "无图片数据"

    @pytest.mark.asyncio
    async def test_empty_fields_returns_error(self):
        """空字段返回错误"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        result = await locator.locate_all_fields(["img1"], {})
        assert result.success is False
        assert result.error == "无字段数据"

    @pytest.mark.asyncio
    async def test_single_page_single_candidate(self):
        """单页单候选：bbox 前缀加 page_index=0"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        with patch.object(locator, "_process_single_page", new=AsyncMock(return_value={"收款人": [10, 20, 30, 40]})):
            result = await locator.locate_all_fields(["img1"], {"收款人": "客户A"})

        assert result.success is True
        assert result.bboxes["收款人"] == [0, 10, 20, 30, 40]

    @pytest.mark.asyncio
    async def test_multi_page_distinct_fields(self):
        """多页不同字段：各带正确 page_index"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))

        async def fake_process(page_idx, img, fields):
            if page_idx == 0:
                return {"收款人": [10, 20, 30, 40]}
            return {"金额": [50, 60, 70, 80]}

        with patch.object(locator, "_process_single_page", new=fake_process):
            result = await locator.locate_all_fields(["img1", "img2"], {"收款人": "客户A", "金额": "100"})

        assert result.success is True
        assert result.bboxes["收款人"] == [0, 10, 20, 30, 40]
        assert result.bboxes["金额"] == [1, 50, 60, 70, 80]

    @pytest.mark.asyncio
    async def test_page_exception_skipped(self):
        """单页异常被跳过，其他页结果保留"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))

        async def fake_process(page_idx, img, fields):
            if page_idx == 0:
                raise Exception("page 0 failed")
            return {"金额": [50, 60, 70, 80]}

        with patch.object(locator, "_process_single_page", new=fake_process):
            result = await locator.locate_all_fields(["img1", "img2"], {"金额": "100"})

        assert result.success is True
        assert "金额" in result.bboxes
        assert result.bboxes["金额"][0] == 1  # 来自 page 1

    @pytest.mark.asyncio
    async def test_multi_candidate_validation(self):
        """多候选触发 validate_field_location 验证，选最高分"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))

        async def fake_process(page_idx, img, fields):
            # 两页都返回同一字段
            if page_idx == 0:
                return {"收款人": [10, 20, 30, 40]}
            return {"收款人": [50, 60, 70, 80]}

        # page1 候选得分高
        async def fake_validate(img, name, val, bbox):
            return 1.0 if bbox == [50, 60, 70, 80] else 0.0

        with (
            patch.object(locator, "_process_single_page", new=fake_process),
            patch.object(locator, "validate_field_location", new=fake_validate),
        ):
            result = await locator.locate_all_fields(["img1", "img2"], {"收款人": "客户A"})

        assert result.success is True
        # 选高分候选 page1
        assert result.bboxes["收款人"] == [1, 50, 60, 70, 80]

    @pytest.mark.asyncio
    async def test_strips_data_uri_prefix_in_images(self):
        """批量输入中 data:image 前缀被剥离"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        captured_images = []

        async def fake_process(page_idx, img, fields):
            captured_images.append(img)
            return {}

        with patch.object(locator, "_process_single_page", new=fake_process):
            await locator.locate_all_fields(["data:image/jpeg;base64,DATA1"], {"收款人": "客户A"})

        assert captured_images == ["DATA1"]


# ============================================================
# 9. FieldLocator.validate_field_location（Mock client）
# ============================================================
class TestValidateFieldLocation:
    @pytest.mark.asyncio
    async def test_returns_one_on_yes(self):
        """VLM 回答 YES 返回 1.0"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        locator.client.call_vision_model = AsyncMock(return_value={"choices": [{"message": {"content": "YES"}}]})
        locator.client.parse_model_response = MagicMock(return_value="YES")

        img_b64 = _make_image_b64()
        score = await locator.validate_field_location(img_b64, "收款人", "客户A", [0, 0, 100, 100])
        assert score == 1.0

    @pytest.mark.asyncio
    async def test_returns_zero_on_no(self):
        """VLM 回答 NO 返回 0.0"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        locator.client.call_vision_model = AsyncMock(return_value={"choices": [{"message": {"content": "NO"}}]})
        locator.client.parse_model_response = MagicMock(return_value="NO")

        img_b64 = _make_image_b64()
        score = await locator.validate_field_location(img_b64, "收款人", "客户A", [0, 0, 100, 100])
        assert score == 0.0

    @pytest.mark.asyncio
    async def test_exception_returns_zero(self):
        """异常时返回 0.0 不崩溃"""
        locator = FieldLocator(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
        # 传入无效 base64 触发异常
        score = await locator.validate_field_location("!!!invalid!!!", "收款人", "客户A", [0, 0, 100, 100])
        assert score == 0.0


# ============================================================
# 10. 坐标系统与千分制校验
# ============================================================
class TestCoordinateSystem:
    @staticmethod
    def test_thousand_scale_range():
        """千分制坐标应在 0-1000 范围"""
        bbox = parse_single_bbox('{"bbox": [0, 0, 1000, 1000]}')
        assert all(0 <= c <= 1000 for c in bbox)

    @staticmethod
    def test_bbox_ordering():
        """bbox 坐标顺序 x1<x2, y1<y2 的合法用例"""
        bbox = parse_single_bbox('{"bbox": [100, 200, 300, 400]}')
        assert bbox[0] < bbox[2]
        assert bbox[1] < bbox[3]

    @staticmethod
    def test_pixel_conversion_formula():
        """千分制→像素换算公式：pixel = bbox/1000 * image_size"""
        bbox_x = 500  # 千分制
        image_width = 1920
        pixel_x = bbox_x / 1000 * image_width
        assert pixel_x == 960
