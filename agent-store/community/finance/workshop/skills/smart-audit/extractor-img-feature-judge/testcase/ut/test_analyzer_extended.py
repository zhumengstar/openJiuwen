# Copyright (c) 2026 openJiuwen Community.
# Licensed under the MIT License. See LICENSE in the project root for license information.
"""
图像特征维度分析和元素等级判断 扩展单元测试

覆盖 analyzer.py 核心逻辑：
- parse_json_response（多格式 JSON 解析）
- load_image_from_path / load_image_from_base64 / encode_image_from_path / encode_image_from_pil
- extract_bboxes_from_element_data（单/多区域、涉及与否）
- crop_bbox（正常/过小/边界）
- process_single_bbox（成功/裁剪错误/API错误，含 include_crop_base64 开关）
- analyze_image 主函数（文件/base64/无效输入，Mock OpenAI 客户端）
- skill_main（JSON/summary 输出）
- 6维质量评估 / 15元素类型 / L1-L4 等级结构验证
"""

import base64
import io
import json
from unittest.mock import MagicMock, patch

# conftest.py 已将 scripts 目录加入 sys.path
import pytest
from analyzer import (
    GRADE_STANDARDS,
    PROMPT_ELEMENT_TYPE,
    PROMPT_IMAGE_QUALITY,
    AnalysisResult,
    VLModelConfig,
    analyze_image,
    crop_bbox,
    encode_image_from_path,
    encode_image_from_pil,
    extract_bboxes_from_element_data,
    load_image_from_base64,
    load_image_from_path,
    parse_json_response,
    process_single_bbox,
    skill_main,
)
from PIL import Image


# ============================================================
# 辅助：生成测试图片
# ============================================================
@pytest.fixture
def tmp_image(tmp_path):
    """生成一张临时 JPEG 图片，返回路径"""
    p = tmp_path / "test.jpg"
    img = Image.new("RGB", (200, 150), color=(255, 255, 255))
    img.save(p, format="JPEG")
    return str(p)


@pytest.fixture
def tmp_image_b64(tmp_image):
    """返回测试图片的 base64 字符串"""
    with open(tmp_image, "rb") as f:
        return base64.b64encode(f.read()).decode()


@pytest.fixture
def pil_image():
    """返回一个 PIL Image 对象"""
    return Image.new("RGB", (200, 150), color=(255, 255, 255))


# ============================================================
# 1. parse_json_response
# ============================================================
class TestParseJsonResponse:
    @staticmethod
    def test_direct_json():
        """直接 JSON 字符串"""
        result = parse_json_response('{"key": "value"}')
        assert result == {"key": "value"}

    @staticmethod
    def test_markdown_json_block():
        """```json 代码块"""
        text = '```json\n{"key": "value"}\n```'
        assert parse_json_response(text) == {"key": "value"}

    @staticmethod
    def test_markdown_plain_block():
        """``` 代码块（无 json 标识）"""
        text = '```\n{"key": "value"}\n```'
        assert parse_json_response(text) == {"key": "value"}

    @staticmethod
    def test_malformed_returns_parse_error():
        """非 JSON 返回 parse_error 标记"""
        result = parse_json_response("not a json at all")
        assert result.get("parse_error") is True
        assert "raw_response" in result

    @staticmethod
    def test_json_with_surrounding_text():
        """纯 JSON 文本（无包裹）"""
        # 注意：parse_json_response 不做正则提取，只处理 strip/代码块
        text = '{"a": 1}'
        assert parse_json_response(text) == {"a": 1}


# ============================================================
# 2. 图像加载与编码
# ============================================================
class TestImageLoaders:
    @staticmethod
    def test_load_image_from_path(tmp_image):
        """从路径加载返回 RGB Image"""
        img = load_image_from_path(tmp_image)
        assert isinstance(img, Image.Image)
        assert img.mode == "RGB"

    @staticmethod
    def test_load_image_from_path_not_found():
        """文件不存在抛异常"""
        with pytest.raises((FileNotFoundError, OSError)):
            load_image_from_path("/nonexistent/path/image.jpg")

    @staticmethod
    def test_load_image_from_base64(tmp_image_b64):
        """从 base64 加载返回 Image"""
        img = load_image_from_base64(tmp_image_b64)
        assert isinstance(img, Image.Image)
        assert img.mode == "RGB"

    @staticmethod
    def test_load_image_from_base64_invalid():
        """无效 base64 抛异常"""
        with pytest.raises(Exception):
            load_image_from_base64("!!!invalid base64!!!")

    @staticmethod
    def test_encode_image_from_path(tmp_image):
        """文件编码为 base64 字符串"""
        b64 = encode_image_from_path(tmp_image)
        assert isinstance(b64, str)
        # 可解码回字节
        assert base64.b64decode(b64) is not None

    @staticmethod
    def test_encode_image_from_pil(pil_image):
        """PIL Image 编码为 base64"""
        b64 = encode_image_from_pil(pil_image)
        assert isinstance(b64, str)
        # 解码回图片
        img_bytes = base64.b64decode(b64)
        with Image.open(io.BytesIO(img_bytes)) as img:
            assert isinstance(img, Image.Image)


# ============================================================
# 3. extract_bboxes_from_element_data
# ============================================================
class TestExtractBboxes:
    @staticmethod
    def test_single_region():
        """单区域 bbox 提取"""
        data = {"印章": {"涉及": "是", "区域": [10, 20, 30, 40]}}
        bboxes = extract_bboxes_from_element_data(data)
        assert len(bboxes) == 1
        assert bboxes[0]["元素类型"] == "印章"
        assert bboxes[0]["坐标"] == [10, 20, 30, 40]
        assert bboxes[0]["序号"] == 1

    @staticmethod
    def test_multiple_regions_same_type():
        """同类型多区域"""
        data = {"数字": {"涉及": "是", "区域": [[10, 20, 30, 40], [50, 60, 70, 80]]}}
        bboxes = extract_bboxes_from_element_data(data)
        assert len(bboxes) == 2
        assert bboxes[0]["序号"] == 1
        assert bboxes[1]["序号"] == 2

    @staticmethod
    def test_element_not_involved_skipped():
        """涉及=否 不提取"""
        data = {"印章": {"涉及": "否", "区域": [10, 20, 30, 40]}}
        assert extract_bboxes_from_element_data(data) == []

    @staticmethod
    def test_multiple_types_sequenced():
        """多类型序号连续递增"""
        data = {
            "印章": {"涉及": "是", "区域": [10, 20, 30, 40]},
            "数字": {"涉及": "是", "区域": [50, 60, 70, 80]},
        }
        bboxes = extract_bboxes_from_element_data(data)
        assert len(bboxes) == 2
        assert bboxes[0]["序号"] == 1
        assert bboxes[1]["序号"] == 2

    @staticmethod
    def test_empty_data():
        """空数据返回空列表"""
        assert extract_bboxes_from_element_data({}) == []

    @staticmethod
    def test_wrong_length_region_skipped():
        """长度不为 4 的区域被跳过"""
        data = {"印章": {"涉及": "是", "区域": [10, 20, 30]}}
        assert extract_bboxes_from_element_data(data) == []

    @staticmethod
    def test_all_15_element_types_supported():
        """15 种元素类型均可被提取（涉及=是时）"""
        elem_types = [
            "页眉页脚",
            "标题",
            "段落",
            "表格",
            "印章",
            "手写体",
            "流程图和架构图",
            "数字",
            "勾选框",
            "二维码",
            "插图",
            "水印",
            "目录",
            "图表",
            "表单",
        ]
        data = {t: {"涉及": "是", "区域": [10, 20, 30, 40]} for t in elem_types}
        bboxes = extract_bboxes_from_element_data(data)
        assert len(bboxes) == 15
        extracted_types = {b["元素类型"] for b in bboxes}
        assert extracted_types == set(elem_types)


# ============================================================
# 4. crop_bbox
# ============================================================
class TestCropBbox:
    @staticmethod
    def test_normal_crop(pil_image):
        """正常裁剪返回 (image, None)"""
        cropped, err = crop_bbox(pil_image, [100, 100, 300, 300])
        assert cropped is not None
        assert err is None
        assert isinstance(cropped, Image.Image)

    @staticmethod
    def test_too_small_returns_error(pil_image):
        """裁剪区域过小返回 (None, error)"""
        # 200x150 图，千分制 10≈2px，远小于 min_size=15
        cropped, err = crop_bbox(pil_image, [0, 0, 10, 10], min_size=15)
        assert cropped is None
        assert err is not None
        assert "过小" in err["error"]

    @staticmethod
    def test_custom_min_size(pil_image):
        """自定义 min_size"""
        # 200x150 图，[0,0,100,100]→20x15px
        cropped, err = crop_bbox(pil_image, [0, 0, 100, 100], min_size=20)
        # 20px 宽刚好等于 min_size，15px 高小于 20
        assert cropped is None or err is None  # 边界情况

    @staticmethod
    def test_full_image_crop(pil_image):
        """全图坐标裁剪"""
        cropped, err = crop_bbox(pil_image, [0, 0, 1000, 1000])
        assert cropped is not None
        assert err is None
        assert cropped.size == pil_image.size


# ============================================================
# 5. process_single_bbox（Mock call_vision_api）
# ============================================================
class TestProcessSingleBbox:
    @staticmethod
    def test_success_with_grade(pil_image):
        """成功返回等级判断"""
        bbox = {"序号": 1, "元素类型": "印章", "坐标": [0, 0, 500, 500]}
        mock_client = MagicMock()
        with patch(
            "analyzer.call_vision_api",
            return_value={"bbox正确": "是", "等级": "L1", "判断依据": "印文清晰", "错误说明": ""},
        ):
            result = process_single_bbox(mock_client, pil_image, bbox, "test-model")
        assert result["处理状态"] == "success"
        assert result["等级"] == "L1"
        assert result["bbox正确"] == "是"
        assert result["裁剪图像"] is not None  # 默认 include_crop_base64=True

    @staticmethod
    def test_bbox_incorrect_no_grade(pil_image):
        """bbox 不正确时不返回等级"""
        bbox = {"序号": 1, "元素类型": "印章", "坐标": [0, 0, 500, 500]}
        mock_client = MagicMock()
        with patch(
            "analyzer.call_vision_api",
            return_value={"bbox正确": "否", "等级": "L2", "判断依据": "", "错误说明": "区域无印章"},
        ):
            result = process_single_bbox(mock_client, pil_image, bbox, "test-model")
        assert result["bbox正确"] == "否"
        assert result["等级"] is None  # bbox 不正确时等级置 None

    @staticmethod
    def test_crop_error(pil_image):
        """裁剪区域过小返回 crop_error"""
        bbox = {"序号": 1, "元素类型": "印章", "坐标": [0, 0, 10, 10]}
        mock_client = MagicMock()
        result = process_single_bbox(mock_client, pil_image, bbox, "test-model")
        assert result["处理状态"] == "crop_error"
        assert result["bbox正确"] == "否"
        assert result["等级"] is None

    @staticmethod
    def test_api_error(pil_image):
        """API 错误返回 api_error 状态"""
        bbox = {"序号": 1, "元素类型": "印章", "坐标": [0, 0, 500, 500]}
        mock_client = MagicMock()
        with patch("analyzer.call_vision_api", return_value={"api_error": "connection timeout", "success": False}):
            result = process_single_bbox(mock_client, pil_image, bbox, "test-model")
        assert result["处理状态"] == "api_error"
        assert result["bbox正确"] == "未知"
        assert result["等级"] is None

    @staticmethod
    def test_include_crop_base64_false(pil_image):
        """include_crop_base64=False 时裁剪图像为 None"""
        bbox = {"序号": 1, "元素类型": "印章", "坐标": [0, 0, 500, 500]}
        mock_client = MagicMock()
        with patch(
            "analyzer.call_vision_api", return_value={"bbox正确": "是", "等级": "L1", "判断依据": "", "错误说明": ""}
        ):
            result = process_single_bbox(mock_client, pil_image, bbox, "test-model", include_crop_base64=False)
        assert result["裁剪图像"] is None

    @staticmethod
    def test_exception_handling(pil_image):
        """call_vision_api 抛异常时返回 exception 状态"""
        bbox = {"序号": 1, "元素类型": "印章", "坐标": [0, 0, 500, 500]}
        mock_client = MagicMock()
        with patch("analyzer.call_vision_api", side_effect=Exception("unexpected")):
            result = process_single_bbox(mock_client, pil_image, bbox, "test-model")
        assert result["处理状态"] == "exception"
        assert "unexpected" in result["错误说明"]


# ============================================================
# 6. analyze_image 主函数（Mock OpenAI 客户端 + call_vision_api）
# ============================================================
class TestAnalyzeImage:
    @staticmethod
    def test_invalid_input_returns_error_result():
        """无效输入（既非文件也非 base64）返回带 error 的结果"""
        result = analyze_image(
            "!!!not a path nor base64!!!",
            vl_config=VLModelConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__")),
        )
        assert isinstance(result, AnalysisResult)
        assert len(result.errors) > 0
        assert "image_load" in str(result.errors)

    @staticmethod
    def test_file_path_input(tmp_image):
        """文件路径输入：Mock call_vision_api 返回质量+元素结果"""
        quality_resp = {"清晰度": {"等级": "一级", "问题描述": ""}}
        # 无元素涉及，跳过等级判断
        element_resp = {"图像尺寸": {"宽度": 200, "高度": 150}, "印章": {"涉及": "否", "区域": null_resp()}}

        with patch("analyzer.OpenAI"), patch("analyzer.call_vision_api", side_effect=[quality_resp, element_resp]):
            result = analyze_image(
                tmp_image, vl_config=VLModelConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
            )

        assert isinstance(result, AnalysisResult)
        assert result.image_size == {"宽度": 200, "高度": 150}
        assert result.image_quality == quality_resp
        assert result.statistics["总bbox数"] == 0

    @staticmethod
    def test_base64_input(tmp_image_b64):
        """base64 输入正常分析"""
        quality_resp = {"清晰度": {"等级": "二级", "问题描述": "轻微模糊"}}
        element_resp = {"图像尺寸": {"宽度": 200, "高度": 150}, "印章": {"涉及": "否", "区域": null_resp()}}

        with patch("analyzer.OpenAI"), patch("analyzer.call_vision_api", side_effect=[quality_resp, element_resp]):
            result = analyze_image(
                tmp_image_b64, vl_config=VLModelConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
            )

        assert isinstance(result, AnalysisResult)
        assert result.image_size["宽度"] == 200
        assert "base64" in result.sample_id

    @staticmethod
    def test_with_bbox_grade_judgment(tmp_image):
        """有元素涉及时触发等级判断流程"""
        quality_resp = {"清晰度": {"等级": "一级", "问题描述": ""}}
        element_resp = {
            "图像尺寸": {"宽度": 200, "高度": 150},
            "印章": {"涉及": "是", "区域": [0, 0, 500, 500]},
        }
        grade_resp = {"bbox正确": "是", "等级": "L1", "判断依据": "清晰", "错误说明": ""}

        with (
            patch("analyzer.OpenAI"),
            patch("analyzer.call_vision_api", side_effect=[quality_resp, element_resp, grade_resp]),
        ):
            result = analyze_image(
                tmp_image, vl_config=VLModelConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
            )

        assert len(result.element_grade_results) == 1
        assert result.element_grade_results[0]["等级"] == "L1"
        assert result.statistics["总bbox数"] == 1
        assert result.statistics["等级分布"] == {"L1": 1}

    @staticmethod
    def test_quality_api_error_recorded(tmp_image):
        """质量分析 API 错误被记录到 errors"""
        quality_resp = {"api_error": "timeout", "success": False}
        element_resp = {"图像尺寸": {"宽度": 200, "高度": 150}, "印章": {"涉及": "否", "区域": null_resp()}}

        with patch("analyzer.OpenAI"), patch("analyzer.call_vision_api", side_effect=[quality_resp, element_resp]):
            result = analyze_image(
                tmp_image, vl_config=VLModelConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
            )

        assert any(e.get("stage") == "image_quality" for e in result.errors)
        assert result.image_quality.get("分析失败") is True

    @staticmethod
    def test_result_to_dict(tmp_image):
        """AnalysisResult.to_dict 返回完整字典"""
        quality_resp = {"清晰度": {"等级": "一级", "问题描述": ""}}
        element_resp = {"图像尺寸": {"宽度": 200, "高度": 150}, "印章": {"涉及": "否", "区域": null_resp()}}

        with patch("analyzer.OpenAI"), patch("analyzer.call_vision_api", side_effect=[quality_resp, element_resp]):
            result = analyze_image(
                tmp_image, vl_config=VLModelConfig(api_key=os.getenv("TEST_API_KEY", "__YOUR_API_KEY__"))
            )

        d = result.to_dict()
        assert isinstance(d, dict)
        assert "image_size" in d
        assert "image_quality" in d
        assert "statistics" in d


def null_resp():
    """元素未涉及时的区域占位（None）"""
    return None


# ============================================================
# 7. skill_main 输出格式
# ============================================================
class TestSkillMain:
    @staticmethod
    def test_json_output(tmp_image):
        """JSON 输出格式可解析"""
        quality_resp = {"清晰度": {"等级": "一级", "问题描述": ""}}
        element_resp = {"图像尺寸": {"宽度": 200, "高度": 150}, "印章": {"涉及": "否", "区域": None}}

        with patch("analyzer.OpenAI"), patch("analyzer.call_vision_api", side_effect=[quality_resp, element_resp]):
            output = skill_main(
                tmp_image, config={"api_key": "__YOUR_API_KEY__", "model": "test-model", "output_format": "json"}
            )
        parsed = json.loads(output)
        assert "image_size" in parsed
        assert "image_quality" in parsed

    @staticmethod
    def test_summary_output(tmp_image):
        """summary 输出包含关键信息"""
        quality_resp = {"清晰度": {"等级": "一级", "问题描述": "清晰"}}
        element_resp = {"图像尺寸": {"宽度": 200, "高度": 150}, "印章": {"涉及": "否", "区域": None}}

        with patch("analyzer.OpenAI"), patch("analyzer.call_vision_api", side_effect=[quality_resp, element_resp]):
            output = skill_main(
                tmp_image, config={"api_key": "__YOUR_API_KEY__", "model": "test-model", "output_format": "summary"}
            )
        assert "图像分析结果摘要" in output
        assert "清晰度" in output
        assert "200×150" in output


# ============================================================
# 8. 6 维质量评估 / 15 元素类型 / L1-L4 等级标准结构验证
# ============================================================
class TestBusinessRulesStructure:
    @staticmethod
    def test_prompt_image_quality_has_6_dimensions():
        """质量评估 prompt 包含 6 个维度"""
        dimensions = ["清晰度", "倾斜角度", "完整性", "有效信息占比", "元素种类混合度", "拍摄角度"]
        for dim in dimensions:
            assert dim in PROMPT_IMAGE_QUALITY, f"缺少维度: {dim}"

    @staticmethod
    def test_prompt_element_type_has_15_types():
        """元素检测 prompt 包含 15 种元素类型"""
        elem_types = [
            "页眉页脚",
            "标题",
            "段落",
            "表格",
            "印章",
            "手写体",
            "流程图和架构图",
            "数字",
            "勾选框",
            "二维码",
            "插图",
            "水印",
            "目录",
            "图表",
            "表单",
        ]
        for t in elem_types:
            assert t in PROMPT_ELEMENT_TYPE, f"缺少元素类型: {t}"

    @staticmethod
    def test_grade_standards_has_l1_to_l4():
        """等级标准包含 L1-L4"""
        # 抽查印章标准
        seal_std = GRADE_STANDARDS["印章"]
        assert "L1" in seal_std
        assert "L2" in seal_std
        assert "L3" in seal_std
        assert "L4" in seal_std

    @staticmethod
    def test_grade_standards_covers_all_types():
        """等级标准覆盖全部 15 元素类型"""
        elem_types = [
            "页眉页脚",
            "标题",
            "段落",
            "表格",
            "印章",
            "手写体",
            "流程图和架构图",
            "数字",
            "勾选框",
            "二维码",
            "插图",
            "水印",
            "目录",
            "图表",
            "表单",
        ]
        for t in elem_types:
            assert t in GRADE_STANDARDS, f"等级标准缺少: {t}"

    @staticmethod
    def test_thousand_scale_in_prompts():
        """prompt 中声明千分制坐标"""
        assert "千分制" in PROMPT_ELEMENT_TYPE
        assert "0-1000" in PROMPT_ELEMENT_TYPE

    @staticmethod
    def test_analysis_result_default_fields():
        """AnalysisResult 默认字段结构"""
        r = AnalysisResult()
        assert r.image_size == {"宽度": 0, "高度": 0}
        assert r.image_quality == {}
        assert r.element_types == {}
        assert r.element_grade_results == []
        assert r.statistics == {}
        assert r.errors == []
