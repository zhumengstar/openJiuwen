"""
数据源接入模块
支持 akshare (A股) 和 yfinance (美股/港股) 两种开源数据源。
获取个股行情、基准指数收益、无风险利率数据，完成清洗对齐。
"""

import logging
from datetime import datetime, timezone

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)

# 数据源可用性标记
_AKSHARE_AVAILABLE = False
_YFINANCE_AVAILABLE = False

try:
    import akshare as ak

    _AKSHARE_AVAILABLE = True
    logger.info("akshare 数据源可用")
except ImportError:
    logger.warning("akshare 未安装，A股数据功能不可用。请执行: pip install akshare")

try:
    import yfinance as yf

    _YFINANCE_AVAILABLE = True
    logger.info("yfinance 数据源可用")
except ImportError:
    logger.warning("yfinance 未安装，美股/港股数据功能不可用。请执行: pip install yfinance")

# ---------- 默认配置 ----------
TRADING_DAYS_PER_YEAR = 252
DEFAULT_RISK_FREE_RATE = 0.025  # 默认年化无风险利率 2.5%


def _validate_dates(start_date: str, end_date: str) -> tuple:
    """校验并转换日期格式"""
    fmt = "%Y-%m-%d"
    try:
        start = datetime.strptime(start_date, fmt)
        end = datetime.strptime(end_date, fmt)
    except ValueError as e:
        raise ValueError(f"日期格式错误，请使用 YYYY-MM-DD 格式: start={start_date}, end={end_date}") from e
    if start >= end:
        raise ValueError(f"起始日期必须早于结束日期: start={start_date}, end={end_date}")
    return start, end


def _clean_price_data(df: pd.DataFrame, price_col: str = "close") -> pd.Series:
    """
    清洗价格数据：去重、前向填充缺失值、去除首尾NaN
    返回收益率序列 (日简单收益率)
    """
    if df.empty:
        raise ValueError("输入数据为空")
    # 去重（保留最后一条）
    if df.index.duplicated().any():
        df = df[~df.index.duplicated(keep="last")]
    # 排序
    df = df.sort_index()
    # 前向填充缺失值
    df[price_col] = df[price_col].ffill()
    # 去除首尾NaN
    prices = df[price_col].dropna()
    if len(prices) < 2:
        raise ValueError(f"有效价格数据不足（仅 {len(prices)} 条），无法计算收益率")
    # 计算日收益率
    returns = prices.pct_change().dropna()
    return returns


def fetch_stock_prices(
    symbols: list[str],
    start_date: str,
    end_date: str,
    source: str = "akshare",
) -> pd.DataFrame:
    """
    批量获取个股历史行情，返回日收益率DataFrame

    参数:
        symbols: 股票代码列表，如 ["DEMO000.SZ", "DEMO001.SH"] (akshare) 或 ["AAPL", "MSFT"] (yfinance)
        start_date: 起始日期 "YYYY-MM-DD"
        end_date: 结束日期 "YYYY-MM-DD"
        source: 数据源 "akshare" / "yfinance"

    返回:
        DataFrame: 每列一只股票，值为日收益率，索引为日期
    """
    _validate_dates(start_date, end_date)
    all_returns = {}

    if source == "akshare" and _AKSHARE_AVAILABLE:
        for symbol in symbols:
            try:
                # akshare 获取A股日线数据
                # 解析代码：DEMO000.SZ → symbol=DEMO000, market=sz
                parts = symbol.replace(".SZ", ".sz").replace(".SH", ".sh").split(".")
                if len(parts) == 2:
                    code, market = parts[0], parts[1].lower()
                else:
                    code, market = symbol, "sz"
                df = ak.stock_zh_a_hist(
                    symbol=code,
                    period="daily",
                    start_date=start_date.replace("-", ""),
                    end_date=end_date.replace("-", ""),
                    adjust="qfq",
                )  # 前复权
                if df.empty:
                    logger.warning(f"akshare: {symbol} 无数据返回")
                    continue
                df["日期"] = pd.to_datetime(df["日期"])
                df = df.set_index("日期")
                returns = _clean_price_data(df, price_col="收盘")
                all_returns[symbol] = returns
            except Exception as e:
                logger.error(f"akshare 获取 {symbol} 失败: {e}")

    elif source == "yfinance" and _YFINANCE_AVAILABLE:
        for symbol in symbols:
            try:
                ticker = yf.Ticker(symbol)
                df = ticker.history(start=start_date, end=end_date)
                if df.empty:
                    logger.warning(f"yfinance: {symbol} 无数据返回")
                    continue
                returns = _clean_price_data(df, price_col="Close")
                all_returns[symbol] = returns
            except Exception as e:
                logger.error(f"yfinance 获取 {symbol} 失败: {e}")
    else:
        raise RuntimeError(f"数据源 {source} 不可用或未安装对应库")

    if not all_returns:
        raise RuntimeError("未获取到任何股票数据，请检查代码和网络")

    # 对齐所有股票日期
    result = pd.DataFrame(all_returns).dropna()
    logger.info(f"获取 {len(result.columns)} 只股票数据，对齐后 {len(result)} 个交易日")
    return result


def fetch_benchmark(
    benchmark: str,
    start_date: str,
    end_date: str,
    source: str = "akshare",
) -> pd.Series:
    """
    获取基准指数收益率序列

    参数:
        benchmark: 指数代码
            akshare: "DEMO000.SH" (示例指数A), "DEMO001.SH" (示例指数B)
            yfinance: "DEMO002.NYSE" (示例指数C), "DEMO003.HKEX" (示例指数D)
        start_date: 起始日期
        end_date: 结束日期
        source: 数据源

    返回:
        Series: 日收益率，索引为日期
    """
    _validate_dates(start_date, end_date)

    if source == "akshare" and _AKSHARE_AVAILABLE:
        try:
            df = ak.stock_zh_index_daily(symbol=f"sh{benchmark}" if benchmark.startswith("000") else benchmark)
            if df.empty:
                raise ValueError(f"akshare: 指数 {benchmark} 无数据")
            df["date"] = pd.to_datetime(df["date"])
            df = df.set_index("date")
            df = df.loc[start_date:end_date]
            returns = _clean_price_data(df, price_col="close")
            return returns
        except Exception as e:
            logger.error(f"akshare 获取指数失败: {e}，尝试 yfinance 备用")

    if _YFINANCE_AVAILABLE:
        try:
            # 尝试 yfinance 作为备用
            ticker = yf.Ticker(benchmark)
            df = ticker.history(start=start_date, end=end_date)
            if not df.empty:
                returns = _clean_price_data(df, price_col="Close")
                return returns
        except Exception as e2:
            logger.error(f"yfinance 备用获取指数也失败: {e2}")

    raise RuntimeError(f"无法获取基准指数 {benchmark} 数据")


def fetch_risk_free_rate(start_date: str, end_date: str) -> pd.Series:
    """
    获取无风险利率（年化），默认使用1年期国债收益率

    返回:
        Series: 日度无风险利率（年化值，按日平摊），索引为日期
    """
    _validate_dates(start_date, end_date)
    start = datetime.strptime(start_date, "%Y-%m-%d")
    end = datetime.strptime(end_date, "%Y-%m-%d")
    date_range = pd.date_range(start=start, end=end, freq="B")  # 交易日

    try:
        if _AKSHARE_AVAILABLE:
            # 尝试获取中国1年期国债收益率
            bond_df = ak.bond_zh_us_rate()
            if "中国国债收益率1年" in bond_df.columns:
                bond_df["日期"] = pd.to_datetime(bond_df["日期"])
                bond_df = bond_df.set_index("日期")
                bond_df = bond_df.sort_index()
                rate_series = bond_df["中国国债收益率1年"] / 100.0  # 转为小数
                rate_series = rate_series.reindex(date_range, method="ffill")
                rate_series = rate_series.fillna(DEFAULT_RISK_FREE_RATE)
                logger.info(f"获取1年期国债收益率，均值: {rate_series.mean():.4f}")
                return rate_series
    except Exception as e:
        logger.warning(f"获取国债收益率失败: {e}，使用默认值 {DEFAULT_RISK_FREE_RATE}")

    # 默认恒定值
    logger.info(f"使用默认无风险利率: {DEFAULT_RISK_FREE_RATE}")
    return pd.Series(DEFAULT_RISK_FREE_RATE, index=date_range)


def generate_synthetic_data(
    n_stocks: int = 5,
    n_days: int = 252,
    seed: int = None,
    quotes_info: dict = None,
) -> tuple:
    """
    生成模拟数据用于测试与演示。
    当提供 quotes_info 时，会根据当前行情调整模拟参数（涨跌方向、波动水平）。

    参数:
        n_stocks: 股票数量
        n_days: 交易日数
        seed: 随机种子（None=每次不同）
        quotes_info: 实时行情数据 {symbol: {change_pct, ...}}

    返回:
        (stock_returns, benchmark_returns, weights) 元组
    """
    if seed is not None:
        np.random.seed(seed)
    dates = pd.date_range(end=datetime.now(tz=timezone.utc).astimezone(), periods=n_days, freq="B")

    # 根据行情数据调整基准参数
    market_bias = 0.0  # 基准收益偏向
    market_vol_adj = 1.0  # 波动率调整
    if quotes_info:
        changes = [q.get("change_pct", 0) or 0 for q in quotes_info.values()]
        if changes:
            avg_change = np.mean(changes)
            # 当前平均涨跌幅映射为基准偏向（-5% → 偏负，+3% → 偏正）
            market_bias = np.clip(avg_change / 100.0, -0.02, 0.02) / TRADING_DAYS_PER_YEAR
            # 波动大的行情增加模拟波动
            vol_spread = np.std(changes) if len(changes) > 1 else 0
            market_vol_adj = 1.0 + min(abs(vol_spread) / 200.0, 0.8)

    # 生成基准收益率
    benchmark_vol = 0.20 * market_vol_adj / np.sqrt(TRADING_DAYS_PER_YEAR)
    benchmark_daily_mean = 0.10 / TRADING_DAYS_PER_YEAR + market_bias * 2
    benchmark_returns = pd.Series(
        np.random.randn(n_days) * benchmark_vol + benchmark_daily_mean,
        index=dates,
        name="benchmark",
    )

    # 生成个股收益率（基于CAPM + 特质噪声）
    # Alpha 对称分布：行情好偏正，行情差偏负
    alpha_mid = market_bias * TRADING_DAYS_PER_YEAR * 2
    stock_data = {}
    betas = np.random.uniform(0.5, 1.5, n_stocks)
    alphas = np.random.uniform(alpha_mid - 0.04, alpha_mid + 0.04, n_stocks) / TRADING_DAYS_PER_YEAR

    for i in range(n_stocks):
        idio_vol = np.random.uniform(0.15, 0.35) * market_vol_adj
        idio_vol = idio_vol / np.sqrt(TRADING_DAYS_PER_YEAR)
        noise = np.random.randn(n_days) * idio_vol
        stock_ret = alphas[i] + betas[i] * benchmark_returns.values + noise
        stock_data[f"STOCK_{i + 1}"] = stock_ret

    stock_returns = pd.DataFrame(stock_data, index=dates)

    # 随机权重
    raw_weights = np.random.rand(n_stocks)
    weights = raw_weights / raw_weights.sum()

    logger.info(f"生成模拟数据: {n_stocks}只股票, {n_days}个交易日")
    return stock_returns, benchmark_returns, pd.Series(weights, index=stock_returns.columns)
