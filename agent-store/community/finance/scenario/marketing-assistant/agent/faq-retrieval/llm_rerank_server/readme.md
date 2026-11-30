LLM ReRank 方案
采用StructBERT FAQ问答-中文-金融领域-base
地址：https://modelscope.cn/models/iic/nlp_structbert_faq-question-answering_chinese-finance-base
注意，由于模型需要通过modelscope启动，且modelscope依赖的其他pip包版本较低，不兼容python3.12版本
所以请单独准备一个干净的python3.11的环境安装依赖包
pip install -r ./requirements.txt
请先下载模型，然后将模型权重拷贝到内网环境
modelscope download --model iic/nlp_structbert_faq-question-answering_chinese-finance-base  --local_dir ./models