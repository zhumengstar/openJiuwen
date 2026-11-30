import json
import logging
import os
import shutil
import uuid
from datetime import datetime, timezone

from PIL import Image, ImageDraw, ImageFont

try:
    from werkzeug.utils import secure_filename
except ModuleNotFoundError:
    def secure_filename(value):
        safe = []
        for char in value or "":
            if char.isalnum() or char in ("-", "_"):
                safe.append(char)
            elif char in (".", " "):
                safe.append("_")
        return "".join(safe).strip("_")


IMAGE_EXTENSIONS = ('.png', '.jpg', '.jpeg', '.webp', '.bmp')

logger = logging.getLogger(__name__)


class EvalDatasetManager:
    def __init__(self, root_dir):
        self.root_dir = root_dir
        os.makedirs(self.root_dir, exist_ok=True)

    @staticmethod
    def _safe_id(dataset_id):
        safe = secure_filename(dataset_id or "").replace(".", "_")
        if not safe:
            safe = f"dataset_{datetime.now(timezone.utc).astimezone().strftime('%Y%m%d_%H%M%S')}"
        return safe

    def _dataset_dir(self, dataset_id):
        dataset_id = self._safe_id(dataset_id)
        path = os.path.abspath(os.path.join(self.root_dir, dataset_id))
        root = os.path.abspath(self.root_dir)
        if not path.startswith(root + os.sep) and path != root:
            raise ValueError("无效的数据集 ID")
        return path

    def _manifest_path(self, dataset_id):
        return os.path.join(self._dataset_dir(dataset_id), "manifest.json")

    @staticmethod
    def _now():
        return datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds")

    def _trash_dir(self):
        """回收站目录：删除的文件/数据集移入此处，支持人工恢复，避免直接物理删除。"""
        path = os.path.join(self.root_dir, ".trash")
        os.makedirs(path, exist_ok=True)
        return path

    def _move_to_trash(self, src_path, label):
        """将文件或目录移入回收站（带时间戳），失败则回退为不删除并记录。"""
        if not os.path.exists(src_path):
            return None
        ts = datetime.now(timezone.utc).astimezone().strftime("%Y%m%d_%H%M%S")
        safe_label = secure_filename(label) or "item"
        dest = os.path.join(self._trash_dir(), f"{safe_label}_{ts}")
        try:
            shutil.move(src_path, dest)
            return dest
        except Exception:
            # 移动失败则保留原文件，避免静默丢失
            return None

    def list_datasets(self):
        datasets = []
        for name in sorted(os.listdir(self.root_dir)):
            manifest_path = os.path.join(self.root_dir, name, "manifest.json")
            if not os.path.isfile(manifest_path):
                continue
            try:
                manifest = self.read_manifest(name)
            except Exception as exc:
                logger.warning("跳过无法解析的数据集目录 %s: %s", name, exc)
                continue
            datasets.append({
                "id": manifest.get("id", name),
                "name": manifest.get("name", name),
                "description": manifest.get("description", ""),
                "case_count": len(manifest.get("cases", [])),
                "updated_at": manifest.get("updated_at"),
                "path": os.path.join(self.root_dir, name),
            })
        return datasets

    def read_manifest(self, dataset_id):
        with open(self._manifest_path(dataset_id), "r", encoding="utf-8") as f:
            return json.load(f)

    def write_manifest(self, dataset_id, manifest):
        dataset_id = self._safe_id(dataset_id)
        dataset_dir = self._dataset_dir(dataset_id)
        os.makedirs(dataset_dir, exist_ok=True)
        manifest["id"] = dataset_id
        manifest.setdefault("name", dataset_id)
        manifest.setdefault("description", "")
        manifest.setdefault("cases", [])
        manifest["updated_at"] = self._now()
        manifest.setdefault("created_at", manifest["updated_at"])
        with open(self._manifest_path(dataset_id), "w", encoding="utf-8") as f:
            json.dump(manifest, f, ensure_ascii=False, indent=2)
        return manifest

    def create_dataset(self, dataset_id=None, name=None, description=""):
        dataset_id = self._safe_id(dataset_id or name or "")
        if os.path.exists(self._manifest_path(dataset_id)):
            raise ValueError(f"数据集已存在: {dataset_id}")
        manifest = {
            "id": dataset_id,
            "name": name or dataset_id,
            "description": description or "",
            "created_at": self._now(),
            "updated_at": self._now(),
            "cases": [],
        }
        return self.write_manifest(dataset_id, manifest)

    def update_dataset(self, dataset_id, updates):
        manifest = self.read_manifest(dataset_id)
        for key in ("name", "description", "cases"):
            if key in updates:
                manifest[key] = updates[key]
        return self.write_manifest(dataset_id, manifest)

    def delete_dataset(self, dataset_id):
        dataset_dir = self._dataset_dir(dataset_id)
        if not os.path.isdir(dataset_dir):
            raise FileNotFoundError(dataset_id)
        # 软删除：移入回收站而非直接 shutil.rmtree，便于误删恢复
        self._move_to_trash(dataset_dir, dataset_id)

    def get_case(self, dataset_id, case_id):
        manifest = self.read_manifest(dataset_id)
        for case in manifest.get("cases", []):
            if case.get("id") == case_id:
                return case
        raise KeyError(f"样本不存在: {case_id}")

    def update_case(self, dataset_id, case_id, updates):
        manifest = self.read_manifest(dataset_id)
        for case in manifest.get("cases", []):
            if case.get("id") == case_id:
                for key in (
                    "is_ai_generated",
                    "is_tampered",
                    "tamper_type",
                    "expected_business_verdict",
                    "tampered_regions",
                    "notes",
                ):
                    if key in updates:
                        case[key] = updates[key]
                self.write_manifest(dataset_id, manifest)
                return case
        raise KeyError(f"样本不存在: {case_id}")

    def delete_case(self, dataset_id, case_id, delete_file=False):
        manifest = self.read_manifest(dataset_id)
        cases = manifest.get("cases", [])
        kept = []
        removed = None
        for case in cases:
            if case.get("id") == case_id:
                removed = case
            else:
                kept.append(case)
        if removed is None:
            raise KeyError(f"样本不存在: {case_id}")

        manifest["cases"] = kept
        if delete_file:
            image_path = os.path.abspath(os.path.join(self._dataset_dir(dataset_id), removed.get("path", "")))
            dataset_dir = self._dataset_dir(dataset_id)
            if image_path.startswith(dataset_dir + os.sep) and os.path.exists(image_path):
                # 软删除：移入回收站而非直接 os.remove，便于误删恢复
                self._move_to_trash(image_path, f"{dataset_id}_{removed.get('id', 'case')}")
        self.write_manifest(dataset_id, manifest)
        return removed

    def _image_dir(self, dataset_id):
        path = os.path.join(self._dataset_dir(dataset_id), "images")
        os.makedirs(path, exist_ok=True)
        return path

    @staticmethod
    def _case_id(prefix):
        return f"{secure_filename(prefix)[:40]}_{uuid.uuid4().hex[:8]}"

    def _copy_image(self, dataset_id, source_path, case_id):
        ext = os.path.splitext(source_path)[1].lower() or ".jpg"
        filename = f"{case_id}{ext}"
        destination = os.path.join(self._image_dir(dataset_id), filename)
        shutil.copy2(source_path, destination)
        return os.path.join("images", filename)

    def _save_upload(self, dataset_id, file_storage, case_id):
        ext = os.path.splitext(file_storage.filename or "")[1].lower() or ".jpg"
        filename = f"{case_id}{ext}"
        destination = os.path.join(self._image_dir(dataset_id), filename)
        file_storage.save(destination)
        return destination, os.path.join("images", filename)

    @staticmethod
    def _tamper_bbox(width, height):
        x1 = int(width * 0.19)
        y1 = int(height * 0.235)
        x2 = int(width * 0.60)
        y2 = int(height * 0.315)
        return [x1, y1, x2, y2]

    @staticmethod
    def _font(size):
        candidates = [
            "/System/Library/Fonts/PingFang.ttc",
            "/System/Library/Fonts/Supplemental/Arial Unicode.ttf",
            "/Library/Fonts/Arial.ttf",
        ]
        for path in candidates:
            if os.path.exists(path):
                try:
                    return ImageFont.truetype(path, size)
                except OSError:
                    logger.debug("字体加载失败，尝试下一个候选: %s", path)
        return ImageFont.load_default()

    def _generate_tampered_image(self, source_path, destination_path):
        image = Image.open(source_path).convert("RGB")
        width, height = image.size
        bbox = self._tamper_bbox(width, height)
        draw = ImageDraw.Draw(image)
        x1, y1, x2, y2 = bbox
        draw.rounded_rectangle([x1, y1, x2, y2], radius=6, fill=(250, 250, 250))
        text = "2026.2.26"
        font = self._font(max(18, int((y2 - y1) * 0.72)))
        text_box = draw.textbbox((0, 0), text, font=font)
        text_w = text_box[2] - text_box[0]
        text_h = text_box[3] - text_box[1]
        tx = x1 + max(0, (x2 - x1 - text_w) // 2)
        ty = y1 + max(0, (y2 - y1 - text_h) // 2) - 2
        draw.text((tx, ty), text, fill=(10, 10, 10), font=font)
        image.save(destination_path, quality=95)
        return bbox

    @staticmethod
    def _add_case(manifest, case):
        manifest.setdefault("cases", []).append(case)

    def add_images(self, dataset_id, file_storages, labels=None, synthesize=False):
        manifest = self.read_manifest(dataset_id)
        labels = labels or {}
        added = []
        for file_storage in file_storages:
            if not file_storage.filename:
                continue
            ext = os.path.splitext(file_storage.filename)[1].lower()
            if ext not in IMAGE_EXTENSIONS:
                continue

            base_name = os.path.splitext(secure_filename(file_storage.filename))[0] or "upload"
            clean_id = self._case_id(base_name)
            saved_abs, saved_rel = self._save_upload(dataset_id, file_storage, clean_id)
            clean_case = {
                "id": clean_id,
                "path": saved_rel,
                "source_filename": file_storage.filename,
                "is_ai_generated": bool(labels.get("is_ai_generated", False)),
                "is_tampered": bool(labels.get("is_tampered", False)),
                "tamper_type": labels.get("tamper_type", "none"),
                "expected_business_verdict": labels.get("expected_business_verdict", "real"),
                "tampered_regions": labels.get("tampered_regions", []),
            }
            self._add_case(manifest, clean_case)
            added.append(clean_case)

            if synthesize:
                tamper_id = self._case_id(f"{base_name}_synthetic_tamper")
                tamper_rel = os.path.join("images", f"{tamper_id}.jpg")
                tamper_abs = os.path.join(self._dataset_dir(dataset_id), tamper_rel)
                bbox = self._generate_tampered_image(saved_abs, tamper_abs)
                tamper_case = {
                    "id": tamper_id,
                    "path": tamper_rel,
                    "source_case_id": clean_id,
                    "is_ai_generated": False,
                    "is_tampered": True,
                    "tamper_type": "synthetic_date_text_replacement",
                    "expected_business_verdict": "tampered_suspected",
                    "tampered_regions": [{"label": "synthetic_date", "bbox": bbox}],
                }
                self._add_case(manifest, tamper_case)
                added.append(tamper_case)

        self.write_manifest(dataset_id, manifest)
        return added

    def generate_from_directory(self, dataset_id, source_dir, name=None, description="", synthesize=True):
        dataset_id = self._safe_id(dataset_id or name or "")
        if not os.path.isdir(source_dir):
            raise ValueError("源目录不存在")
        if not os.path.exists(self._manifest_path(dataset_id)):
            self.create_dataset(dataset_id, name=name or dataset_id, description=description)

        manifest = self.read_manifest(dataset_id)
        added = []
        for root, dirs, files in os.walk(source_dir):
            for filename in sorted(files):
                if not filename.lower().endswith(IMAGE_EXTENSIONS):
                    continue
                source_path = os.path.join(root, filename)
                base_name = os.path.splitext(secure_filename(filename))[0] or "image"
                clean_id = self._case_id(base_name)
                clean_rel = self._copy_image(dataset_id, source_path, clean_id)
                clean_case = {
                    "id": clean_id,
                    "path": clean_rel,
                    "source_filename": filename,
                    "is_ai_generated": False,
                    "is_tampered": False,
                    "tamper_type": "none",
                    "expected_business_verdict": "real",
                    "tampered_regions": [],
                }
                self._add_case(manifest, clean_case)
                added.append(clean_case)

                if synthesize:
                    tamper_id = self._case_id(f"{base_name}_synthetic_tamper")
                    tamper_rel = os.path.join("images", f"{tamper_id}.jpg")
                    tamper_abs = os.path.join(self._dataset_dir(dataset_id), tamper_rel)
                    bbox = self._generate_tampered_image(source_path, tamper_abs)
                    tamper_case = {
                        "id": tamper_id,
                        "path": tamper_rel,
                        "source_case_id": clean_id,
                        "is_ai_generated": False,
                        "is_tampered": True,
                        "tamper_type": "synthetic_date_text_replacement",
                        "expected_business_verdict": "tampered_suspected",
                        "tampered_regions": [{"label": "synthetic_date", "bbox": bbox}],
                    }
                    self._add_case(manifest, tamper_case)
                    added.append(tamper_case)

        self.write_manifest(dataset_id, manifest)
        return {"dataset": self.read_manifest(dataset_id), "added": added}
