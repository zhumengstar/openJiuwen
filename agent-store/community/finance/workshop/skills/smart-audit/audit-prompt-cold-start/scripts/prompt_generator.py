"""
提示词生成器核心逻辑

根据规则文档生成结构化提示词，支持迭代优化
"""

import json
import logging
from pathlib import Path
from typing import Any

import yaml

logger = logging.getLogger(__name__)


class PromptGenerator:
    """提示词生成器"""

    def __init__(self, llm_config: dict[str, Any]):
        """
        初始化生成器

        Args:
            llm_config: 文本模型配置
                - api_key: str
                - base_url: str
                - model: str (default: "__YOUR_LLM_MODEL__")
                - temperature: float
                - max_tokens: int
        """
        self.llm_config = llm_config
        self.generator_prompt = self._load_meta_prompt("generator_meta.yaml")
        self.evaluator_prompt = self._load_meta_prompt("evaluator_meta.yaml")
        self.improver_prompt = self._load_meta_prompt("improver_meta.yaml")

    @staticmethod
    def _load_meta_prompt(filename: str) -> str:
        """从 YAML 配置文件加载 meta-prompt"""
        config_path = Path(__file__).parent / "configs" / filename
        with open(config_path, encoding="utf-8") as f:
            config = yaml.safe_load(f)
        return config["prompt"]

    def generate(self, rule_document: str) -> dict[str, Any]:
        """
        根据规则文档生成提示词（仅生成，不优化）

        Args:
            rule_document: 规则文档（Markdown格式）

        Returns:
            {"success": True, "data": {"prompt": "...", "score": null, "iterations": 0}}
        """
        try:
            from pg_text_llm_client import call_text_llm

            # 构建用户提示
            user_prompt = f"# 规则文档\n\n{rule_document}\n\n请根据上述规则文档生成结构化的审核提示词。"

            # 调用文本LLM生成提示词
            logger.info(f"开始生成提示词，规则文档长度: {len(rule_document)} 字符")
            generated_prompt = call_text_llm(
                system_prompt=self.generator_prompt, user_prompt=user_prompt, llm_config=self.llm_config
            )

            return {"success": True, "data": {"prompt": generated_prompt, "score": None, "iterations": 0}}

        except Exception as e:
            logger.error(f"生成提示词失败: {e}", exc_info=True)
            return {"success": False, "error": str(e)}

    def evaluate(self, rule_document: str, generated_prompt: str) -> dict[str, Any]:
        """
        评估生成的提示词质量

        Args:
            rule_document: 原始规则文档
            generated_prompt: 生成的提示词

        Returns:
            评估结果JSON（5个维度分数 + 总分 + 通过状态）
        """
        try:
            from pg_text_llm_client import call_text_llm

            # 构建评估输入
            user_prompt = f"""# 原始规则文档

{rule_document}

# 生成的提示词

{generated_prompt}

请评估上述提示词的质量。"""

            # 调用LLM评估
            logger.info("开始评估提示词质量")
            evaluation_text = call_text_llm(
                system_prompt=self.evaluator_prompt, user_prompt=user_prompt, llm_config=self.llm_config
            )

            # 解析JSON结果
            evaluation = self.parse_evaluation(evaluation_text)
            return {"success": True, "data": evaluation}

        except Exception as e:
            logger.error(f"评估提示词失败: {e}", exc_info=True)
            return {"success": False, "error": str(e)}

    def improve(self, current_prompt: str, evaluation: dict[str, Any]) -> dict[str, Any]:
        """
        根据评估结果改进提示词

        Args:
            current_prompt: 当前提示词
            evaluation: 评估结果JSON

        Returns:
            {"success": True, "data": {"prompt": "改进后的提示词"}}
        """
        try:
            from pg_text_llm_client import call_text_llm

            # 构建改进输入
            evaluation_json = json.dumps(evaluation, ensure_ascii=False, indent=2)
            user_prompt = f"""# 评估报告

```json
{evaluation_json}
```

# 当前提示词

{current_prompt}

请根据评估报告改进上述提示词。"""

            # 调用LLM改进
            logger.info("开始改进提示词")
            improved_prompt = call_text_llm(
                system_prompt=self.improver_prompt, user_prompt=user_prompt, llm_config=self.llm_config
            )

            return {"success": True, "data": {"prompt": improved_prompt}}

        except Exception as e:
            logger.error(f"改进提示词失败: {e}", exc_info=True)
            return {"success": False, "error": str(e)}

    def generate_and_optimize(
        self, rule_document: str, target_score: float = 8.0, max_iterations: int = 3
    ) -> dict[str, Any]:
        """
        生成提示词并迭代优化直到达标

        Args:
            rule_document: 规则文档
            target_score: 目标分数（默认8.0）
            max_iterations: 最大迭代次数（默认3）

        Returns:
            {
                "success": True,
                "data": {
                    "prompt": "最终提示词",
                    "score": 8.5,
                    "iterations": 2,
                    "history": [...]
                }
            }
        """
        try:
            # 第1步：初始生成
            gen_result = self.generate(rule_document)
            if not gen_result["success"]:
                return gen_result

            current_prompt = gen_result["data"]["prompt"]
            history = [{"iteration": 0, "prompt": current_prompt, "score": None}]

            # 第2步：迭代优化
            last_score = 0.0
            for iteration in range(1, max_iterations + 1):
                logger.info(f"开始第 {iteration} 轮优化")

                # 评估
                eval_result = self.evaluate(rule_document, current_prompt)
                if not eval_result["success"]:
                    return eval_result

                evaluation = eval_result["data"]
                score = evaluation.get("total", 0.0)
                passed = evaluation.get("passed", False)
                last_score = score

                history[-1]["score"] = score
                history[-1]["evaluation"] = evaluation

                # 检查是否达标
                if passed or score >= target_score:
                    logger.info(f"提示词已达标，分数: {score}")
                    break

                # 改进
                improve_result = self.improve(current_prompt, evaluation)
                if not improve_result["success"]:
                    return improve_result

                current_prompt = improve_result["data"]["prompt"]
                history.append({"iteration": iteration, "prompt": current_prompt, "score": None})

            return {
                "success": True,
                "data": {
                    "prompt": current_prompt,
                    "score": last_score,
                    "iterations": len(history) - 1,
                    "history": history,
                },
            }

        except Exception as e:
            logger.error(f"生成并优化提示词失败: {e}", exc_info=True)
            return {"success": False, "error": str(e)}

    @staticmethod
    def parse_evaluation(evaluation_text: str) -> dict[str, Any]:
        """解析评估结果JSON"""
        import re

        # 尝试直接解析
        try:
            return json.loads(evaluation_text)
        except json.JSONDecodeError:
            pass

        # 尝试提取JSON代码块
        json_match = re.search(r"```(?:json)?\s*(\{.*?\})\s*```", evaluation_text, re.DOTALL)
        if json_match:
            try:
                return json.loads(json_match.group(1))
            except json.JSONDecodeError:
                pass

        # 尝试提取大括号内容
        brace_match = re.search(r"\{.*\}", evaluation_text, re.DOTALL)
        if brace_match:
            try:
                return json.loads(brace_match.group(0))
            except json.JSONDecodeError:
                pass

        logger.warning(f"无法解析评估结果: {evaluation_text[:200]}")
        return {
            "completeness": 0,
            "accuracy": 0,
            "structure": 0,
            "executability": 0,
            "consistency": 0,
            "total": 0.0,
            "passed": False,
            "missing_items": [],
            "inaccurate_items": [],
            "improvement_suggestions": [],
        }
