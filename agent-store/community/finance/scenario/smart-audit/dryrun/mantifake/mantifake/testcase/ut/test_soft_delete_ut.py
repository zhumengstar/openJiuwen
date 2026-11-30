"""UT：EvalDatasetManager 软删除——delete_dataset / delete_case 移入 .trash 回收站。

对应 FCC 修复：FW.能力边界与代码一致（硬删 shutil.rmtree/os.remove → 软删除回收站）。
纯逻辑测试，不依赖 Flask app / 权重 / 样图。
"""
import os
import sys
import tempfile

sys.path.append(os.path.join(os.path.dirname(__file__), "..", "..", "server"))

from eval_dataset_manager import EvalDatasetManager


class _MockFileStorage:
    def __init__(self, filename):
        self.filename = filename

    @staticmethod
    def save(destination):
        with open(destination, "wb") as f:
            f.write(b"mock-image-bytes")


def _make_manager(tmp):
    return EvalDatasetManager(tmp)


def test_delete_dataset_moves_to_trash_not_removed():
    """delete_dataset 应把数据集目录移入 .trash/，原目录消失但回收站有副本。"""
    with tempfile.TemporaryDirectory() as tmp:
        manager = _make_manager(tmp)
        manager.create_dataset("ds1", "DS1", "")
        ds_dir = os.path.join(tmp, "ds1")
        assert os.path.isdir(ds_dir)

        manager.delete_dataset("ds1")

        # 原目录已不在
        assert not os.path.isdir(ds_dir), "delete_dataset 后原目录仍存在，疑似硬删"
        # 回收站里有副本
        trash = os.path.join(tmp, ".trash")
        assert os.path.isdir(trash), ".trash 回收站未创建"
        items = os.listdir(trash)
        assert any("ds1" in it for it in items), f"回收站未找到 ds1 副本: {items}"


def test_delete_case_with_file_moves_image_to_trash():
    """delete_case(delete_file=True) 应把图片文件移入 .trash/，而非 os.remove 直接删除。"""
    with tempfile.TemporaryDirectory() as tmp:
        manager = _make_manager(tmp)
        manager.create_dataset("ds1", "DS1", "")
        case = manager.add_images("ds1", [_MockFileStorage("pic.jpg")], {})[0]
        case_id = case["id"]
        # 找到实际图片路径
        image_abs = os.path.join(tmp, "ds1", case["path"])
        assert os.path.isfile(image_abs), "样图未落盘"

        manager.delete_case("ds1", case_id, delete_file=True)

        # 图片原位置已移走
        assert not os.path.isfile(image_abs), "delete_case 后图片仍在原位，疑似硬删"
        # 回收站里有副本
        trash = os.path.join(tmp, ".trash")
        assert os.path.isdir(trash)
        items = os.listdir(trash)
        assert any("pic" in it or case_id in it for it in items), f"回收站未找到图片副本: {items}"


def test_delete_dataset_idempotent_on_missing():
    """删除不存在的数据集应抛 FileNotFoundError，不影响回收站。"""
    with tempfile.TemporaryDirectory() as tmp:
        manager = _make_manager(tmp)
        try:
            manager.delete_dataset("nope")
            assert False, "应抛 FileNotFoundError"
        except FileNotFoundError:
            pass
