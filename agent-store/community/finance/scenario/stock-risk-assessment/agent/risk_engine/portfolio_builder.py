"""
组合构建模块
根据个股持仓权重计算组合加权日收益率。支持动态权重、不等权重、空仓场景。
"""

import logging

import pandas as pd

logger = logging.getLogger(__name__)


def calculate_portfolio_returns(
    stock_returns: pd.DataFrame,
    weights: pd.Series,
) -> pd.Series:
    """
    根据个股收益率和持仓权重计算组合加权日收益率

    参数:
        stock_returns: DataFrame，每列一只股票，值为日收益率，索引为日期
        weights: Series，索引为股票代码，值为权重（自动归一化）

    返回:
        Series: 组合日收益率序列

    示例:
        >>> returns = pd.DataFrame({"A": [0.01, -0.02], "B": [0.02, 0.01]})
        >>> weights = pd.Series({"A": 0.6, "B": 0.4})
        >>> calculate_portfolio_returns(returns, weights)
    """
    if stock_returns.empty:
        raise ValueError("股票收益率数据为空")
    if weights.empty:
        raise ValueError("权重数据为空")

    # 权重归一化
    weights = weights / weights.sum()

    # 只保留有收益数据的股票
    # 保持权重中的顺序，避免 set 操作打乱列顺序
    common_stocks = [s for s in weights.index if s in stock_returns.columns]
    if not common_stocks:
        raise ValueError(
            f"权重中的股票 {list(weights.index)} 与收益率数据中的股票 {list(stock_returns.columns)} 无交集"
        )
    if len(common_stocks) < len(weights):
        missing = set(weights.index) - set(common_stocks)
        logger.warning(f"部分股票无收益率数据，已排除: {missing}")
        weights = weights[common_stocks]
        weights = weights / weights.sum()

    # 提取相关股票收益率
    sub_returns = stock_returns[common_stocks]

    # 加权计算组合收益率
    portfolio_returns = (sub_returns * weights.values).sum(axis=1)

    logger.info(
        f"组合构建完成: {len(common_stocks)}只股票, "
        f"{len(portfolio_returns)}个交易日, "
        f"年化收益率: {portfolio_returns.mean() * 252:.4f}"
    )
    return portfolio_returns


def calculate_weights_from_holdings(
    holdings: list[dict],
    total_value: float | None = None,
) -> pd.Series:
    """
    从持仓列表计算权重

    参数:
        holdings: 持仓列表，每项 {"symbol": "DEMO000.SZ", "shares": 1000, "price": 12.5}
                  或 {"symbol": "DEMO000.SZ", "market_value": 12500}（市值）
                  或 {"symbol": "DEMO000.SZ", "weight": 0.3}（直接权重）
        total_value: 组合总市值，若不提供则自动计算

    返回:
        Series: 股票代码 → 权重

    示例:
        >>> h = [{"symbol": "A", "market_value": 60000}, {"symbol": "B", "market_value": 40000}]
        >>> calculate_weights_from_holdings(h)
    """
    symbols = []
    values = []
    has_weight = any("weight" in h for h in holdings)
    has_value = any("market_value" in h or ("shares" in h and "price" in h) for h in holdings)

    if has_weight and has_value:
        raise ValueError("持仓数据类型混用：部分使用 weight，部分使用 market_value/shares。请统一为一种格式后重试。")

    for item in holdings:
        symbol = item["symbol"]
        symbols.append(symbol)

        if "weight" in item:
            values.append(float(item["weight"]))
        elif "market_value" in item:
            values.append(float(item["market_value"]))
        elif "shares" in item and "price" in item:
            values.append(float(item["shares"]) * float(item["price"]))
        else:
            raise ValueError(f"持仓数据格式错误: {item}，需要 weight / market_value / shares+price")

    weights = pd.Series(values, index=symbols, dtype=float)

    # 市值模式：归一化为权重
    if not has_weight:
        if total_value is None:
            total_value = weights.sum()
        if total_value <= 0:
            raise ValueError(f"组合总市值不能为0或负数: {total_value}")
        weights = weights / total_value

    # 权重模式：确保总和为1
    weight_sum = weights.sum()
    if weight_sum <= 0:
        raise ValueError(f"权重总和不能为0: {weight_sum}")
    weights = weights / weight_sum
    logger.info(f"持仓权重计算完成: {len(weights)}只股票")
    return weights


def validate_portfolio_weights(
    weights: pd.Series,
    min_weight: float = 0.0,
    max_weight: float = 0.5,
) -> dict:
    """
    校验组合权重合理性

    返回:
        dict: {"valid": bool, "warnings": [...], "concentration": float (HHI指数)}
    """
    warnings = []

    # 检查空仓
    zero_weights = (weights <= 0).sum()
    if zero_weights > 0:
        warnings.append(f"存在{zero_weights}只零权重或空仓标的")

    # 检查过度集中
    max_w = weights.max()
    if max_w > max_weight:
        warnings.append(f"单只股票最大权重 {max_w:.1%} 超过建议上限 {max_weight:.1%}")

    # HHI 集中度指数
    hhi = (weights**2).sum()
    if hhi > 0.25:
        warnings.append(f"组合HHI集中度 {hhi:.3f}，存在集中风险")
    elif hhi > 0.15:
        warnings.append(f"组合HHI集中度 {hhi:.3f}，适度集中")

    # 股票数量
    n_stocks = len(weights)
    if n_stocks < 5:
        warnings.append(f"组合仅{n_stocks}只股票，分散度不足")
    elif n_stocks < 10:
        warnings.append(f"组合{n_stocks}只股票，建议增加至10只以上以充分分散")

    return {
        "valid": len(warnings) == 0,
        "warnings": warnings,
        "concentration_hhi": round(hhi, 4),
        "n_stocks": n_stocks,
        "max_single_weight": round(max_w, 4),
    }
