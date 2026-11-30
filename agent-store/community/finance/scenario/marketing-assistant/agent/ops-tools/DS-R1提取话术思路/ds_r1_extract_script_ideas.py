import logging

logger = logging.getLogger(__name__)

import concurrent.futures

import pandas as pd
import requests

# 设置默认参数
DEFAULT_API_KEY = "__YOUR_API_KEY__"
DEFAULT_API_URL = "${LLM_API_URL}"
DEFAULT_MODEL_NAME = "${LLM_MODEL_NAME}"
DEFAULT_MAX_WORKERS = 5
DEFAULT_TIMEOUT = 30


class DeepseekProcessor:
    def __init__(self, api_key=None, max_workers=None, api_url=None, model_name=None, timeout=None):
        """
        初始化DeepseekProcessor类

        参数:
            api_key (str): API Key
            max_workers (int): 最大并发数
            api_url (str): API服务URL
            model_name (str): 使用的模型名称
            timeout (int): 请求超时时间
        """
        self.api_key = api_key or DEFAULT_API_KEY
        self.max_workers = max_workers or DEFAULT_MAX_WORKERS
        self.base_url = api_url or DEFAULT_API_URL
        self.model_name = model_name or DEFAULT_MODEL_NAME
        self.timeout = timeout or DEFAULT_TIMEOUT

        # 定义prompt模板
        self.prompt_template = """
        你是一名保险销售专家，请分析以下销售场景的金牌话术，总结出话术思路（得分点）：

        销售场景：{sales_scene}
        子场景：{sub_scene}
        金牌坐席话术：{agent_script}

        请从上述话术中提取2-3个关键得分点，每个得分点用简洁的语言描述。
        """

    def get_headers(self):
        """生成请求头"""
        return {"Content-Type": "application/json", "Authorization": f"Bearer {self.api_key}"}

    def generate_script_idea(self, row):
        """
        为单行数据生成话术思路

        参数:
            row (pd.Series): 包含销售场景、子场景、金牌坐席话术的行数据

        返回:
            dict: 包含原始数据和生成的话术思路
        """
        try:
            # 填充prompt模板
            prompt = self.prompt_template.format(
                sales_scene=row["销售场景"], sub_scene=row["子场景"], agent_script=row["金牌坐席逐字稿"]
            )

            # 构建请求体
            payload = {
                "model": self.model_name,  # 使用配置的模型名称
                "messages": [
                    {"role": "system", "content": "你是一名专业的保险销售话术分析师"},
                    {"role": "user", "content": prompt},
                ],
                "temperature": 0.7,
                "max_tokens": 200,
            }

            # 发送请求
            response = requests.post(self.base_url, headers=self.get_headers(), json=payload, timeout=self.timeout)

            # 处理响应
            if response.status_code == 200:
                result = response.json()
                script_idea = result["choices"][0]["message"]["content"]
            else:
                script_idea = f"请求失败: {response.status_code} - {response.text}"

            # 返回结果
            return {
                "销售场景": row["销售场景"],
                "子场景": row["子场景"],
                "金牌坐席逐字稿": row["金牌坐席逐字稿"],
                "话术思路": script_idea,
            }

        except Exception as e:
            logger.info(f"处理错误: {str(e)}")
            return {
                "销售场景": row["销售场景"],
                "子场景": row["子场景"],
                "金牌坐席逐字稿": row["金牌坐席逐字稿"],
                "话术思路": f"处理异常: {str(e)}",
            }

    def process_dataframe(self, df):
        """
        并发处理整个DataFrame

        参数:
            df (pd.DataFrame): 包含销售话术数据的DataFrame

        返回:
            pd.DataFrame: 包含话术思路的新DataFrame
        """
        results = []
        total_rows = len(df)

        # 使用线程池进行并发处理
        with concurrent.futures.ThreadPoolExecutor(max_workers=self.max_workers) as executor:
            # 提交所有任务
            future_to_row = {
                executor.submit(self.generate_script_idea, row): i for i, (_, row) in enumerate(df.iterrows())
            }

            # 处理完成的任务
            for i, future in enumerate(concurrent.futures.as_completed(future_to_row)):
                row_idx = future_to_row[future]
                try:
                    row_result = future.result()
                    results.append(row_result)
                    done = len(results)
                    if done % 10 == 0 or done == total_rows:
                        logger.info("进度: %s/%s (行索引 %s)", done, total_rows, row_idx)
                except Exception as exc:
                    logger.warning("行 %s 任务失败: %s", row_idx, exc)

        return pd.DataFrame(results)
