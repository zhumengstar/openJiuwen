import json
import logging
import os
import shutil
import tempfile
import threading
import time

import yaml

logger = logging.getLogger(__name__)

CONFIG_DIR = os.path.dirname(os.path.abspath(__file__))
SETTINGS_FILE = os.path.join(CONFIG_DIR, 'config', 'settings.json')
ROUTING_FILE = os.path.join(CONFIG_DIR, 'config', 'routing_strategies.yaml')
SCENARIO_CONFIGS_FILE = os.path.join(CONFIG_DIR, 'config', 'scenario_configs.json')

DEFAULT_SETTINGS = {
    "llm_provider": "__YOUR_LLM_PROVIDER__",
    "llm_api_key": "",
    "llm_base_url": "__YOUR_BASE_URL__",
    "llm_model": "__YOUR_MODEL_ID__",
    "llm_temperature": 0.2,
    "llm_prompt": "",
    "ocr_provider": "__YOUR_LLM_PROVIDER__",
    "ocr_model": "__YOUR_MODEL_ID__",
    "mvss_max_tampered_ratio": 0.15,
    "ai_high_threshold": 0.6,
    "ai_medium_threshold": 0.4,
    "tamper_strong_threshold": 0.25,
    "tamper_medium_threshold": 0.45,
    "tamper_fake_threshold": 0.65,
    "tamper_strong_evidence_threshold": 0.80,
    "enabled_detectors": None,
    "llm_timeout": 600,
    "llm_max_retries": 2,
    "log_level": "INFO",
    "verdict_strategy": "strict",
    "paddleocr_crop_enabled": True,
    "vlm_scope_rules": "",
    "scope_rules": "",
    "scope_rules_apply_to_aide": True,
    "merge_scope_rules_into_prompt": True,
    "judgement_mode": "parallel",
    "serial_thresholds": {
        "all": {"fake": 0.60, "real": 0.30},
        "aide": {"fake": 0.60, "real": 0.30},
        "doctamper": {"fake": 0.55, "real": 0.25},
    },
    "post_filter_enabled": True,
    "post_filter_mean_threshold": 0.50,
    "post_filter_max_threshold": 0.80,
    # 可选 HuggingFace 鉴伪模型：真实 model_id 写入 gitignored settings.json，
    # 公开仓库默认仅留占位符，避免泄露真实社交账号用户名。
    "hf_detector_models": [
        {"id": "__HF_MODEL_ID_1__", "name": "HF: demo_model_001"},
        {"id": "__HF_MODEL_ID_2__", "name": "HF: demo_model_002 (SigLIP)"},
    ],
}

# LLM 字段：保存时若新值缺失，必须从已有配置回填，避免任务运行中
# 因前端发送部分字段而把 API Key 等关键配置清空。
LLM_CRITICAL_KEYS = (
    "llm_provider",
    "llm_api_key",
    "llm_base_url",
    "llm_model",
    "llm_temperature",
    "llm_timeout",
    "llm_max_retries",
    "llm_prompt",
    "vlm_scope_rules",
    "scope_rules",
    "scope_rules_apply_to_aide",
    "merge_scope_rules_into_prompt",
)

# 场景独立配置可覆盖的字段集合（与主设置字段一致）
SCENARIO_OVERRIDABLE_KEYS = (
    "llm_provider",
    "llm_api_key",
    "llm_base_url",
    "llm_model",
    "llm_temperature",
    "llm_timeout",
    "llm_max_retries",
    "llm_prompt",
    "enabled_detectors",
    "verdict_strategy",
    "ai_high_threshold",
    "ai_medium_threshold",
    "tamper_strong_threshold",
    "tamper_medium_threshold",
    "tamper_fake_threshold",
    "tamper_strong_evidence_threshold",
    "mvss_max_tampered_ratio",
    "paddleocr_crop_enabled",
    "vlm_scope_rules",
    "scope_rules",
    "scope_rules_apply_to_aide",
    "merge_scope_rules_into_prompt",
    "judgement_mode",
    "serial_thresholds",
    "post_filter_enabled",
    "post_filter_mean_threshold",
    "post_filter_max_threshold",
)


def _validate_serial_thresholds(value):
    """校验 serial_thresholds 结构：必须含 all/aide/doctamper 三键，每键含 fake/real 两个 [0,1] 浮点。"""
    if not isinstance(value, dict):
        raise ValueError("serial_thresholds 必须是字典")
    required = {"all", "aide", "doctamper"}
    if not required.issubset(value.keys()):
        raise ValueError(f"serial_thresholds 必须包含 {required} 三个键")
    for k in required:
        sub = value[k]
        if not isinstance(sub, dict) or "fake" not in sub or "real" not in sub:
            raise ValueError(f"serial_thresholds.{k} 必须含 fake/real 两个字段")
        for field in ("fake", "real"):
            v = sub[field]
            if not isinstance(v, (int, float)) or isinstance(v, bool) or not (0.0 <= float(v) <= 1.0):
                raise ValueError(f"serial_thresholds.{k}.{field} 必须是 [0,1] 浮点")
    return True

DEFAULT_SCENARIO_CONFIGS = {"scenarios": {}}

# 环境变量覆盖映射：客户部署时通过 -e LLM_API_KEY=xxx 注入 maas 配置，
# 优先级高于 settings.json / scenario_configs.json 中的同名配置。
# 用于客户环境不落地 API key（env 变量只存在于容器进程内存）。
ENV_OVERRIDES = {
    "LLM_API_KEY": "llm_api_key",
    "LLM_BASE_URL": "llm_base_url",
    "LLM_MODEL": "llm_model",
}


def _apply_env_overrides(settings):
    """将 ENV_OVERRIDES 中的环境变量覆盖到 settings 字典上。
    空字符串/未设置时不覆盖，保留文件原值。"""
    if not isinstance(settings, dict):
        return settings
    for env_name, settings_key in ENV_OVERRIDES.items():
        env_val = os.environ.get(env_name)
        if env_val:
            settings[settings_key] = env_val
    return settings



class ConfigManager:
    def __init__(self):
        self._lock = threading.RLock()
        # _raw_settings 保存未叠加环境变量的原始文件配置，作为 save_settings 落盘基底；
        # self.settings 是叠加 env 后的运行时配置（含 env 注入的 LLM_API_KEY 等）。
        # 这样 env 注入的密钥只存在于内存，不会被 save_settings 持久化到 settings.json。
        self._raw_settings = self._read_settings_raw()
        self.settings = _apply_env_overrides(dict(self._raw_settings))
        self.routing_strategies = self.get_routing_strategies()
        self.scenario_configs = self.get_scenario_configs()

    @property
    def raw_settings(self) -> dict:
        """原始文件配置（未叠加环境变量），供诊断与测试只读访问。"""
        return self._raw_settings

    def _read_settings_raw(self):
        """读取原始文件配置（不叠加环境变量）。文件缺失或损坏时回退到默认值。"""
        with self._lock:
            if not os.path.exists(SETTINGS_FILE):
                return dict(DEFAULT_SETTINGS)
            try:
                with open(SETTINGS_FILE, 'r', encoding='utf-8') as f:
                    settings = json.load(f)
            except (ValueError, OSError) as e:
                self._backup_corrupt(SETTINGS_FILE, e)
                settings = dict(DEFAULT_SETTINGS)

            if not isinstance(settings, dict):
                settings = dict(DEFAULT_SETTINGS)

            for key, val in DEFAULT_SETTINGS.items():
                if key not in settings:
                    settings[key] = val

            # 字段迁移：vlm_scope_rules → scope_rules（保留 vlm_scope_rules 兼容旧前端）
            if not settings.get("scope_rules") and settings.get("vlm_scope_rules"):
                settings["scope_rules"] = settings["vlm_scope_rules"]
            # 反向同步：保证 vlm_scope_rules 与 scope_rules 一致，便于旧代码读取
            if settings.get("scope_rules") and settings.get("vlm_scope_rules") != settings.get("scope_rules"):
                settings["vlm_scope_rules"] = settings["scope_rules"]

            return settings

    def get_settings(self):
        """读取主设置（叠加环境变量覆盖）。文件缺失或损坏时回退到默认值。"""
        with self._lock:
            settings = self._read_settings_raw()
            # 环境变量覆盖（客户部署用 -e LLM_API_KEY=xxx 注入，优先于文件值）
            settings = _apply_env_overrides(settings)
            return settings

    def save_settings(self, settings):
        """合并写入：新值覆盖旧值，缺失字段保留旧值，原子落盘。

        落盘基底用 _raw_settings（未叠加环境变量），落盘前剥除环境变量覆盖的
        LLM 配置键——环境注入的 LLM_API_KEY 等只保留在内存 self.settings，
        不持久化到 settings.json。
        """
        with self._lock:
            merged = dict(self._raw_settings) if isinstance(self._raw_settings, dict) else dict(DEFAULT_SETTINGS)
            if isinstance(settings, dict):
                for k, v in settings.items():
                    merged[k] = v

            for k in LLM_CRITICAL_KEYS:
                new_val = merged.get(k)
                old_val = self._raw_settings.get(k) if isinstance(self._raw_settings, dict) else None
                # 布尔字段 False 是合法值，不能用 "not new_val" 当作缺失（否则开关无法切到 False）
                if isinstance(new_val, bool):
                    continue
                if not new_val and old_val:
                    merged[k] = old_val

            # 校验 serial_thresholds 结构
            if "serial_thresholds" in merged and merged["serial_thresholds"] is not None:
                _validate_serial_thresholds(merged["serial_thresholds"])
            # 校验 judgement_mode
            if merged.get("judgement_mode") not in ("parallel", "serial"):
                merged["judgement_mode"] = "parallel"

            self._atomic_write_json(SETTINGS_FILE, merged)
            # 更新落盘基底与运行时配置（运行时配置叠加 env）
            self._raw_settings = merged
            self.settings = _apply_env_overrides(dict(merged))
            return self.settings

    @staticmethod
    def _atomic_write_json(path, data):
        os.makedirs(os.path.dirname(path), exist_ok=True)
        dir_ = os.path.dirname(path)
        fd, tmp_path = tempfile.mkstemp(prefix=".settings_", suffix=".tmp", dir=dir_)
        try:
            with os.fdopen(fd, 'w', encoding='utf-8') as f:
                json.dump(data, f, ensure_ascii=False, indent=2)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp_path, path)
        except Exception:
            try:
                if os.path.exists(tmp_path):
                    os.remove(tmp_path)
            except OSError:
                pass
            raise

    @staticmethod
    def _backup_corrupt(path, exc):
        try:
            if not os.path.exists(path):
                return
            ts = int(time.time())
            backup = f"{path}.corrupt.{ts}"
            shutil.move(path, backup)
            logger.warning("[ConfigManager] 设置文件损坏已备份: %s -> %s (原因: %s)", path, backup, exc)
        except Exception as backup_exc:
            logger.warning("[ConfigManager] 损坏文件备份失败: %s", backup_exc)

    @staticmethod
    def get_routing_strategies():
        if not os.path.exists(ROUTING_FILE):
            return {"scenarios": []}
        with open(ROUTING_FILE, 'r', encoding='utf-8') as f:
            return yaml.safe_load(f)

    def save_routing_strategies(self, strategies):
        with self._lock:
            os.makedirs(os.path.dirname(ROUTING_FILE), exist_ok=True)
            self._atomic_write_yaml(ROUTING_FILE, strategies)
            self.routing_strategies = strategies

    @staticmethod
    def _atomic_write_yaml(path, data):
        os.makedirs(os.path.dirname(path), exist_ok=True)
        dir_ = os.path.dirname(path)
        fd, tmp_path = tempfile.mkstemp(prefix=".routing_", suffix=".tmp", dir=dir_)
        try:
            with os.fdopen(fd, 'w', encoding='utf-8') as f:
                yaml.dump(data, f, allow_unicode=True, sort_keys=False)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp_path, path)
        except Exception:
            try:
                if os.path.exists(tmp_path):
                    os.remove(tmp_path)
            except OSError:
                pass
            raise

    def get_strategy_weights(self, scenario_id):
        scenarios = self.routing_strategies.get("scenarios", [])
        for scenario in scenarios:
            if scenario.get("id") == scenario_id:
                weights = scenario.get("weights", {})
                return weights
        return {}

    # ==================== 场景独立配置 ====================

    def get_scenario_configs(self):
        """读取所有场景的独立配置覆盖。"""
        with self._lock:
            if not os.path.exists(SCENARIO_CONFIGS_FILE):
                return {"scenarios": {}}
            try:
                with open(SCENARIO_CONFIGS_FILE, 'r', encoding='utf-8') as f:
                    data = json.load(f)
            except (ValueError, OSError) as e:
                self._backup_corrupt(SCENARIO_CONFIGS_FILE, e)
                return {"scenarios": {}}
            if not isinstance(data, dict):
                return {"scenarios": {}}
            if "scenarios" not in data:
                data["scenarios"] = {}
            return data

    def save_scenario_configs(self, configs):
        with self._lock:
            self._atomic_write_json(SCENARIO_CONFIGS_FILE, configs)
            self.scenario_configs = configs

    def get_scenario_config(self, scenario_id):
        """返回某场景的独立配置覆盖 {mode, config}。不存在则返回默认 inherit 模式。"""
        with self._lock:
            data = self.scenario_configs.get("scenarios", {}).get(scenario_id)
            if not data:
                return {"mode": "inherit", "config": {}}
            return {
                "mode": data.get("mode", "inherit"),
                "config": data.get("config", {}) or {},
            }

    def set_scenario_config(self, scenario_id, mode, config):
        """保存某场景的独立配置。mode: 'inherit' or 'custom'。"""
        with self._lock:
            configs = self.scenario_configs
            if "scenarios" not in configs:
                configs["scenarios"] = {}
            # 只保留可覆盖字段，过滤掉前端误传的其他字段
            clean_config = {}
            if isinstance(config, dict):
                for k in SCENARIO_OVERRIDABLE_KEYS:
                    if k in config:
                        clean_config[k] = config[k]
            # 校验 serial_thresholds 结构
            if "serial_thresholds" in clean_config and clean_config["serial_thresholds"] is not None:
                _validate_serial_thresholds(clean_config["serial_thresholds"])
            if "judgement_mode" in clean_config and clean_config["judgement_mode"] not in ("parallel", "serial"):
                clean_config["judgement_mode"] = "parallel"
            configs["scenarios"][scenario_id] = {
                "mode": mode if mode in ("inherit", "custom") else "inherit",
                "config": clean_config,
            }
            self.save_scenario_configs(configs)
            return configs["scenarios"][scenario_id]

    def delete_scenario_config(self, scenario_id):
        with self._lock:
            configs = self.scenario_configs
            if scenario_id in configs.get("scenarios", {}):
                del configs["scenarios"][scenario_id]
                self.save_scenario_configs(configs)

    def get_effective_settings(self, scenario_id):
        """返回某场景的有效配置：inherit 时返回主设置；custom 时返回主设置被场景配置覆盖后的合并结果。"""
        with self._lock:
            base = dict(self.settings) if isinstance(self.settings, dict) else dict(DEFAULT_SETTINGS)
            sc = self.get_scenario_config(scenario_id)
            if sc.get("mode") != "custom":
                # 环境变量覆盖仍然生效（场景 inherit 时也用客户 maas）
                return _apply_env_overrides(base)
            custom = sc.get("config", {}) or {}
            merged = dict(base)
            for k in SCENARIO_OVERRIDABLE_KEYS:
                if k in custom:
                    merged[k] = custom[k]
            # 环境变量优先级最高，覆盖场景 custom 配置中的同名键
            return _apply_env_overrides(merged)

    # ==================== 场景 CRUD ====================

    def add_scenario(self, scenario_id, name, description="", weights=None):
        """新增场景到 routing_strategies.yaml。scenario_id 为空时自动生成短 ID。"""
        with self._lock:
            strategies = self.routing_strategies
            scenarios = strategies.get("scenarios", [])
            # ID 缺失时自动生成短 ID（6 位十六进制），避免与现有 ID 冲突
            if not scenario_id:
                import secrets
                existing_ids = {s.get("id") for s in scenarios}
                while True:
                    scenario_id = "sc_" + secrets.token_hex(3)
                    if scenario_id not in existing_ids:
                        break
            else:
                if any(s.get("id") == scenario_id for s in scenarios):
                    raise ValueError(f"场景 ID 已存在: {scenario_id}")
            # 默认权重：与通用场景一致
            if weights is None:
                weights = {
                    "CNNDetection": 0.3,
                    "UniversalFakeDetect": 0.4,
                    "AIDE": 0.3,
                    "SAFE": 0.3,
                    "MIRROR": 0.3,
                    "NFA-ViT": 0.3,
                    "DocTamper (AI)": 0.3,
                    "HF: demo_model_001": 0.0,
                    "HF: demo_model_002 (SigLIP)": 0.0,
                    "MVSS-Net (Tampering)": 1.0,
                    "DocTamper": 1.5,
                    "OCR+Laplacian (Semantic Text)": 2.0,
                    "OCR+Laplacian (AI)": 0.3,
                }
            new_sc = {"id": scenario_id, "name": name, "weights": weights}
            if description:
                new_sc["description"] = description
            scenarios.append(new_sc)
            strategies["scenarios"] = scenarios
            self.save_routing_strategies(strategies)
            # 新场景默认 inherit 模式
            self.set_scenario_config(scenario_id, "inherit", {})
            return new_sc

    def delete_scenario(self, scenario_id):
        """删除场景（同时清除其独立配置）。"""
        with self._lock:
            strategies = self.routing_strategies
            scenarios = strategies.get("scenarios", [])
            new_scenarios = [s for s in scenarios if s.get("id") != scenario_id]
            if len(new_scenarios) == len(scenarios):
                raise ValueError(f"场景不存在: {scenario_id}")
            strategies["scenarios"] = new_scenarios
            self.save_routing_strategies(strategies)
            self.delete_scenario_config(scenario_id)
