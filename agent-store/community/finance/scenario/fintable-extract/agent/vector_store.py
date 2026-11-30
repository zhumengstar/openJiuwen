"""
简单向量存储：基于 TF-IDF 的章节名模糊匹配
"""

import numpy as np
from sklearn.feature_extraction.text import TfidfVectorizer
from sklearn.metrics.pairwise import cosine_similarity


class SimpleVectorStore:
    """轻量级章节匹配器，使用 TF-IDF + 余弦相似度"""

    def __init__(self):
        self._titles = []
        self._nodes = []
        self._vectorizer = TfidfVectorizer(analyzer="char_wb", ngram_range=(2, 4))
        self._matrix = None

    def index(self, nodes):
        """将章节树展平并建立索引"""
        self._titles = []
        self._nodes = []

        def _flatten(node_list):
            for n in node_list:
                title = n.get("title", "")
                if title:
                    self._titles.append(title)
                    self._nodes.append(n)
                if n.get("nodes"):
                    _flatten(n["nodes"])

        _flatten(nodes)

        if self._titles:
            self._matrix = self._vectorizer.fit_transform(self._titles)
        else:
            self._matrix = None

    def search(self, query, top_k=5, threshold=0.1):
        """搜索最匹配的章节，返回 [(title, node, score), ...]"""
        if self._matrix is None or not self._titles:
            return []

        query_vec = self._vectorizer.transform([query])
        scores = cosine_similarity(query_vec, self._matrix)[0]

        results = []
        for idx in np.argsort(scores)[::-1]:
            score = float(scores[idx])
            if score < threshold:
                break
            results.append((self._titles[idx], self._nodes[idx], score))
            if len(results) >= top_k:
                break

        return results
