from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def test_frontend_files_exist():
    assert (ROOT / "frontend" / "index.html").is_file()
    assert (ROOT / "frontend" / "app.js").is_file()
    assert (ROOT / "frontend" / "styles.css").is_file()
    assert (ROOT / "backend" / "README.md").is_file()
