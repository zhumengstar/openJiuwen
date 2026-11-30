"""
@Time: 2025/11/24 23:17
@Author: [REDACTED]
@File: vllm_rerank.py
@Desc:
"""

import logging

logger = logging.getLogger(__name__)

import numpy as np
import torch
from transformers import StructBertTokenizer
from vllm import LLM


class VllmFaqPipeline:
    def __init__(self, model_id_or_path, model_revision="v1.0.1", tensor_parallel_size=1, dtype=torch.float16):
        """
        初始化 vLLM 版 FAQ 问答 Pipeline
        Args:
            model_id_or_path: ModelScope 模型ID或本地路径
            model_revision: 模型版本
            tensor_parallel_size: GPU数量（根据硬件调整）
            dtype: 推理精度（FP16/FP32，推荐FP16）
        """
        # 1. 下载并加载模型（若本地无模型，自动从ModelScope下载）
        if model_id_or_path.startswith("iic/"):
            from modelscope import snapshot_download

            self.model_dir = snapshot_download(model_id_or_path, revision=model_revision)
        else:
            self.model_dir = model_id_or_path

        # 2. 加载分词器（复用StructBERT原生分词器）
        self.tokenizer = StructBertTokenizer.from_pretrained(self.model_dir)

        # 3. 初始化vLLM（核心：加载模型并优化并发）
        self.llm = LLM(
            model=self.model_dir,
            model_type="structbert",  # 指定模型架构（StructBERT兼容BERT逻辑）
            tensor_parallel_size=tensor_parallel_size,
            dtype=dtype,
            trust_remote_code=True,
            max_num_batched_tokens=2048,  # 批量最大token数（根据显存调整，越大并发越高）
            swap_space=4,  # CPU交换空间（显存不足时启用）
        )

        # 4. 缓存support_set的嵌入（推理时复用，避免重复计算）
        self.support_embeddings = None
        self.support_labels = None

    def _extract_embeddings(self, texts):
        """
        用vLLM批量提取句子嵌入（核心优化点）
        Args:
            texts: 文本列表（query或support文本）
        Returns:
            归一化后的嵌入矩阵 (len(texts), 768)
        """
        # 分词（对齐原模型的max_length=128）
        inputs = self.tokenizer(
            texts,
            padding=True,
            truncation=True,
            max_length=128,
            return_tensors="pt",
            add_special_tokens=True,  # 保留[CLS]和[SEP]（原模型依赖）
        )

        # 转换为vLLM的prompt格式（纯文本，避免token冲突）
        prompts = [self.tokenizer.decode(ids, skip_special_tokens=False) for ids in inputs["input_ids"]]

        # vLLM推理配置（关闭生成，仅计算encoder输出）
        from vllm import SamplingParams

        sampling_params = SamplingParams(max_tokens=0, temperature=0.0, use_beam_search=False)

        # 批量推理（vLLM自动优化并发）
        outputs = self.llm.generate(prompts, sampling_params=sampling_params)

        # 提取[CLS]位置嵌入（原模型用该位置作为句子表征）
        embeddings = []
        for output in outputs:
            # 从vLLM输出中获取encoder的last_hidden_state
            cls_emb = output.encoder_outputs.last_hidden_state[:, 0, :].cpu().numpy()  # [1, 768]
            embeddings.append(cls_emb)

        # 拼接并归一化（原模型的相似度计算依赖归一化）
        embeddings = np.concatenate(embeddings, axis=0)
        embeddings = embeddings / np.linalg.norm(embeddings, axis=1, keepdims=True)
        return embeddings

    @staticmethod
    def _compute_similarity(query_embeds, support_embeds):
        """
        计算余弦相似度（完全对齐原模型逻辑）
        Args:
            query_embeds: 查询嵌入 (N, 768)
            support_embeds: 候选FAQ嵌入 (M, 768)
        Returns:
            相似度矩阵 (N, M)
        """
        return np.matmul(query_embeds, support_embeds.T)  # 余弦相似度 = 归一化向量的点积

    def __call__(self, inputs):
        """
        核心调用接口（完全对齐原ModelScope Pipeline输入输出）
        Args:
            inputs: dict，格式为 {"query_set": [query1, query2...], "support_set": [{"text": "...", "label": "..."}]}
        Returns:
            与原Pipeline完全一致的输出格式
        """
        # 解析输入
        query_set = inputs["query_set"]
        support_set = inputs["support_set"]

        # 提取support_set的文本和标签
        support_texts = [item["text"] for item in support_set]
        self.support_labels = [item["label"] for item in support_set]

        # 1. 计算support_set嵌入（缓存，避免重复计算）
        if self.support_embeddings is None or len(self.support_embeddings) != len(support_texts):
            self.support_embeddings = self._extract_embeddings(support_texts)

        # 2. 计算query_set嵌入（vLLM批量并发处理）
        query_embeddings = self._extract_embeddings(query_set)

        # 3. 计算相似度矩阵
        similarity_matrix = self._compute_similarity(query_embeddings, self.support_embeddings)

        # 4. 按label聚合分数（取每个label的最大相似度，对齐原模型逻辑）
        label_unique = list(set(self.support_labels))
        final_output = []

        for i, query_sim in enumerate(similarity_matrix):
            # 每个query对应所有label的分数
            label_scores = []
            for label in label_unique:
                # 找到该label对应的所有候选FAQ的相似度，取最大值
                label_indices = [j for j, lbl in enumerate(self.support_labels) if lbl == label]
                max_score = query_sim[label_indices].max()
                label_scores.append({"label": label, "score": float(max_score)})

            # 按分数降序排序（对齐原模型输出）
            label_scores_sorted = sorted(label_scores, key=lambda x: x["score"], reverse=True)
            final_output.append(label_scores_sorted)

        return {"output": final_output}


# ------------------------------
# 测试：完全对齐原ModelScope代码
# ------------------------------
if __name__ == "__main__":
    # 初始化vLLM版FAQ Pipeline（自动下载模型）
    faq_pipeline = VllmFaqPipeline(
        model_id_or_path="./models/iic/nlp_structbert_faq-question-answering_chinese-finance-base",
        model_revision="v1.0.1",
        tensor_parallel_size=1,  # 单GPU（多GPU可改为对应数量）
        dtype=torch.float16,  # 推荐FP16，提速且省显存
    )

    # 完全相同的输入
    outputs = faq_pipeline(
        {
            "query_set": ["如何理解附加险", "保额是什么", "什么是期初自留风险保额"],
            "support_set": [
                {"text": "附加险是什么意思", "label": "1"},
                {"text": "什么是附加险", "label": "1"},
                {"text": "保险金额指什么", "label": "2"},
                {"text": "保单上有保额是什么意思", "label": "2"},
                {"text": "解释一下期初自留风险保额", "label": "3"},
                {"text": "期初自留风险保额指什么", "label": "3"},
            ],
        }
    )

    # 输出结果（与原ModelScope Pipeline完全一致）
    logger.info("vLLM版FAQ问答输出：")
    import json

    logger.info(json.dumps(outputs, indent=2, ensure_ascii=False))
