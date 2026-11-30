# 环境变量配置

可通过环境变量设置默认配置：

```bash
export VL_API_KEY="__YOUR_API_KEY__"
export VL_MODEL="__YOUR_VL_MODEL__"
export VL_BASE_URL="__YOUR_BASE_URL__"
```

设置后，调用 `analyze_image()` 时可不传 `vl_config` 参数。
