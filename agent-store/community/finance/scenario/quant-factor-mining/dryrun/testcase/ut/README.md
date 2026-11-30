# UT — 量化因子挖掘

本地校验因子代码（禁用关键字、`df['factor']` 赋值约束）。

```bash
pip install -r requirements-dev.txt
pytest test_validate_factor_code.py -q
```

不依赖 dryrun 服务；逻辑与 workshop `validate_factor_code.py` 及 runner `_validate_code` 对齐。
