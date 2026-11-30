import json
import os
import shutil
import sys
import tempfile

import pytest

sys.path.append(os.path.join(os.path.dirname(__file__), "../server"))

from eval_dataset_manager import EvalDatasetManager


@pytest.fixture
def temp_dataset_dir():
    temp_dir = tempfile.mkdtemp()
    yield temp_dir
    shutil.rmtree(temp_dir)


@pytest.fixture
def manager(temp_dataset_dir):
    return EvalDatasetManager(temp_dataset_dir)


def test_create_dataset(manager, temp_dataset_dir):
    ds = manager.create_dataset("test_ds", "Test Dataset", "Description")
    assert ds["id"] == "test_ds"
    assert ds["name"] == "Test Dataset"
    assert ds["description"] == "Description"
    
    manifest_path = os.path.join(temp_dataset_dir, "test_ds", "manifest.json")
    assert os.path.exists(manifest_path)
    
    with open(manifest_path, "r") as f:
        data = json.load(f)
        assert data["id"] == "test_ds"
        assert "cases" in data
        assert len(data["cases"]) == 0


def test_create_dataset_invalid_id(manager):
    ds = manager.create_dataset("../invalid", "Test", "")
    assert ds["id"] == "invalid"
    ds2 = manager.create_dataset("test/id", "Test", "")
    assert ds2["id"] == "test_id"


def test_list_datasets(manager):
    manager.create_dataset("ds1", "DS1", "")
    manager.create_dataset("ds2", "DS2", "")
    
    datasets = manager.list_datasets()
    assert len(datasets) == 2
    ids = [d["id"] for d in datasets]
    assert "ds1" in ids
    assert "ds2" in ids


def test_update_dataset(manager):
    manager.create_dataset("ds1", "DS1", "Desc1")
    updated = manager.update_dataset("ds1", {"name": "New DS1", "description": "New Desc"})
    
    assert updated["name"] == "New DS1"
    assert updated["description"] == "New Desc"
    
    ds = manager.read_manifest("ds1")
    assert ds["name"] == "New DS1"


class MockFileStorage:
    def __init__(self, filename):
        self.filename = filename

    @staticmethod
    def save(destination):
        with open(destination, "w") as f:
            f.write("mock")


def test_add_case_and_update(manager):
    manager.create_dataset("ds1", "DS1", "")
    
    case_data = {
        "is_ai_generated": True,
        "is_tampered": False,
        "expected_business_verdict": "ai_suspected",
        "notes": "Test case"
    }
    
    case = manager.add_images("ds1", [MockFileStorage("fake_image.jpg")], case_data)[0]
    
    assert case["id"].startswith("fake_image")
    assert case["path"].startswith("images/")
    assert case["is_ai_generated"] is True
    assert case["is_tampered"] is False
    assert case["expected_business_verdict"] == "ai_suspected"
    
    ds = manager.read_manifest("ds1")
    assert len(ds["cases"]) == 1
    
    # Update case
    updated_case_data = {
        "is_ai_generated": False,
        "is_tampered": True,
        "tamper_type": "date",
        "tampered_regions": [{"field": "date", "bbox": [0, 0, 10, 10]}],
        "notes": "Updated"
    }
    updated_case = manager.update_case("ds1", case["id"], updated_case_data)
    
    assert updated_case["is_ai_generated"] is False
    assert updated_case["is_tampered"] is True
    assert updated_case["tamper_type"] == "date"
    assert len(updated_case["tampered_regions"]) == 1
    assert updated_case["notes"] == "Updated"


def test_delete_case(manager):
    manager.create_dataset("ds1", "DS1", "")
    case1 = manager.add_images("ds1", [MockFileStorage("img1.jpg")])[0]
    case2 = manager.add_images("ds1", [MockFileStorage("img2.jpg")])[0]
    
    manager.delete_case("ds1", case1["id"])
    
    ds = manager.read_manifest("ds1")
    assert len(ds["cases"]) == 1
    assert ds["cases"][0]["id"] == case2["id"]


def test_delete_dataset(manager):
    manager.create_dataset("ds1", "DS1", "")
    manager.delete_dataset("ds1")
    
    assert len(manager.list_datasets()) == 0
