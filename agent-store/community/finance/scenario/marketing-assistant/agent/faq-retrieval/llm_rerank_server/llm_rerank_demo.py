import logging

logger = logging.getLogger(__name__)

from modelscope.pipelines import pipeline
from modelscope.utils.constant import Tasks

try:
    # 加载FAQ问答管道
    faq_pipeline = pipeline(
        Tasks.faq_question_answering,
        model="./models/iic/nlp_mgimn_faq-question-answering_chinese-finance-base",
        model_revision="v1.0.1",
    )

    # 测试数据
    query_set = ["如何理解附加险", "保额是什么", "什么是期初自留风险保额"]
    support_set = [
        {"text": "附加险是什么意思", "label": "1"},
        {"text": "什么是附加险", "label": "1"},
        {"text": "保险金额指什么", "label": "2"},
        {"text": "保单上有保额是什么意思", "label": "2"},
        {"text": "解释一下期初自留风险保额", "label": "3"},
        {"text": "期初自留风险保额指什么", "label": "3"},
    ]

    # 执行预测
    outputs = faq_pipeline({"query_set": query_set, "support_set": support_set})

    # 打印格式化结果
    logger.info("=" * 80)
    logger.info("FAQ问答模型预测结果")
    logger.info("=" * 80)
    for i, query in enumerate(query_set):
        logger.info(f"\n【查询{i + 1}】：{query}")
        logger.info("-" * 50)
        logger.info("类别匹配结果（得分降序）：")
        for result in outputs["output"][i]:
            label = result["label"]
            score = result["score"]
            # 找到该类别对应的所有支持文本
            support_texts = [item["text"] for item in support_set if item["label"] == label]
            logger.info(f"  类别{label}（得分：{score:.6f}）")
            logger.info(f"  相关FAQ：{support_texts}")

except ImportError as e:
    logger.info(f"导入错误：{e}")
    logger.info("\n请执行以下命令安装兼容依赖：")
    logger.info("pip install -r requirements.txt")
except Exception as e:
    logger.info(f"运行错误：{e}")
    logger.info("\n如果仍有问题，请检查：")
    logger.info("1. 网络是否通畅（模型已下载到本地缓存）")
    logger.info("2. 显卡内存是否充足（该模型需要约2GB显存）")
    logger.info("3. 所有依赖是否安装成功")
