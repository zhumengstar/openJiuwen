# testcase — 智能陪练测试

| 目录 | 类型 | 说明 |
|------|------|------|
| [ut/](ut/) | 单元测试 | 纯函数回归，**无 LLM、无 HTTP** |
| [e2e/](e2e/) | 端到端验收 | **001~009**；经 HTTP 打 Flask 后端 |

## UT

```powershell
pip install -r testcase/ut/requirements-dev.txt
pytest testcase/ut -v
```

## E2E

```powershell
# 先启动服务
cd __YOUR_PROJECT_PATH__/intelligent-training-coach/dryrun
python web_app.py

# 运行 E2E 测试
pip install -r testcase/e2e/requirements-dev.txt
pytest testcase/e2e/test-case-001 -v
# 或一键验收全部：
pytest testcase/e2e -v --html=testcase/reports/e2e_report.html
```

详见 [e2e/README.md](e2e/README.md)。
