# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Host interface for Consumer plugins.

Plugins import Consumer capabilities only through this package; the Consumer
core never imports a plugin and only knows plugins through the registries in
:mod:`plugin_api.extensions`.  The submodules are thin forwards so a Consumer
refactor only has to keep this surface stable.
"""
