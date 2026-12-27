# -*- coding: utf-8 -*-
"""
生成 Android 端一致性测试 fixture.json。

从新浪拉取一组真实 K 线，用 PC 端 pc/screen.py 的 evaluate() 计算期望值；
Android 单测 StockScreenParityTest 用同一份 K 线跑 Kotlin evaluateBars() 逐字段比对。

股票池 = 原有 18 只回归样本 + 新口径下的真实命中股（主板 + 创业板）。
基准日 = 2026-12-04 / 2026-12-14 / 2026-12-15。
每例裁剪到最近 130 根 K 线，控制文件体积。

用法：python tools/gen_fixture.py
"""
import json
import os
import sys
import threading

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "pc"))

import screen as S  # noqa: E402

FIXTURE = os.path.join(
    ROOT, "android", "app", "src", "test", "resources", "fixture.json")

# 原有 18 只回归样本（4 只创业板）
REGRESSION_CODES = [
    "600149", "000430", "300001", "300002", "300003", "300004",
    "600007", "600399", "600778", "601567", "603202", "603693",
    "000014", "000816", "002048", "002354", "002670", "002995",
]
# 放量阳线口径（量 >= 涨停日 1.0 倍、不限涨幅）下的真实命中股
HIT_CODES = ["001338", "002811", "300270", "300921", "000682", "603958"]

ASOF = ["2026-12-04", "2026-12-14", "2026-12-15"]
MAX_BARS = 130

EXPECT_KEYS = [
    "base_date", "close", "chg_pct", "nmc_yi",
    "limit_date", "limit_chg_pct", "limit_body_pct",
    "big_date", "big_chg_pct", "big_vol_ratio",
    "yin_date", "yin_vol_ratio",
    "scr_d2", "scr_d1", "scr_today", "scr_delta", "scr_p5", "scr_p95",
    "score", "missing",
]


STR_KEYS = {"base_date", "limit_date", "big_date", "yin_date", "missing"}


def norm(key, value):
    """PC 端缺失的数值字段是 ""；fixture 里数值字段写 0.0，字符串字段保留 ""。"""
    if key in STR_KEYS:
        return "" if value is None else str(value)
    return 0.0 if value in ("", None) else value


def main():
    codes = REGRESSION_CODES + HIT_CODES
    print("拉取股票列表…")
    all_stocks = {s["code"]: s for s in S.build_candidates(S.fetch_stock_list(verbose=False))}

    klines = {}
    for code in codes:
        st = all_stocks.get(code)
        if not st:
            raise SystemExit("股票列表里找不到 %s" % code)
        bars = S.fetch_kline(st["symbol"])
        if not bars:
            raise SystemExit("拉不到 K 线 %s" % code)
        bars = [b for b in bars if b["day"] <= ASOF[-1]]
        klines[code] = bars[-MAX_BARS:]
        print("  %s %s %d bars" % (code, st["name"], len(klines[code])))

    cases = []
    hits = []
    for code in codes:
        st = all_stocks[code]
        stock = {
            "code": st["code"], "name": st["name"], "symbol": st["symbol"],
            "nmc_yi": st["nmc_yi"], "nmc_yuan": st["nmc_yuan"],
        }
        bars = klines[code]
        for as_of in ASOF:
            S.fetch_kline = lambda symbol, _b=bars: _b
            row = S.evaluate(stock, as_of, {}, threading.Lock())
            if row is None:
                raise SystemExit("evaluate returned None for %s %s" % (code, as_of))
            expect = {k: norm(k, row[k]) for k in EXPECT_KEYS}
            cases.append({
                "stock": stock, "asOf": as_of, "bars": bars, "expect": expect,
            })
            if row["score"] == 5:
                hits.append((code, st["name"], as_of,
                             expect["big_chg_pct"], expect["big_vol_ratio"]))

    with open(FIXTURE, "w", encoding="utf-8") as f:
        json.dump(cases, f, ensure_ascii=False, separators=(",", ":"))
    print("cases=%d hits=%d size=%.0fKB" % (
        len(cases), len(hits), os.path.getsize(FIXTURE) / 1024.0))
    for h in hits:
        print("HIT %s %s %s big=+%s%% vol=%s" % h)


if __name__ == "__main__":
    main()
