# -*- coding: utf-8 -*-
"""
离线自检：不需要联网，用构造的 K 线验证五条条件（含创业板 20% 口径、非一字板）的判定逻辑，
以及筹码集中度的方向性。

运行：python selftest.py

构造的正样本形态（最后三根 K 线）：
  T-2 首板涨停（10.00 → 11.00，最低 9.95，非一字板）
  T-1 放量大阳（11.00 → 11.44，+4%，量 = 涨停日 1.6 倍；涨幅在 0 < 涨幅 ≤ 5% 内）
  T   缩量阴线（高开 11.72 → 收 11.50，量 = 昨日 0.55 倍）
  前面是 140 天 10 元附近的横盘，保证 T-3 不是涨停（首板）。
  浮动股本取得很小，换手率被截断到 0.95，筹码分布 ≈ 当日三角形，
  因此「当日振幅越窄 → 集中度越小」，三天振幅 1.05 → 0.65 → 0.34 逐日收窄。

每个用例只改动一个变量，验证对应条件的开关是否生效。
"""

import datetime
import sys
import threading

import screen as S

BASE_DATE = datetime.date(2024, 1, 1)
AS_OF = "2030-12-31"


def d(i):
    return (BASE_DATE + datetime.timedelta(days=i)).isoformat()


def build(flat=140, base=10.0, vol_base=4e7,
          prev_limit=False,
          lu_pct=0.10, lu_yizi=False,
          big_chg=0.04, big_vol_mult=1.6, big_fake_yang=False,
          gap_down_yang=False, big_low_mult=1.001,
          yin_open_gap=1.005, yin_chg=-0.014, yin_vol_mult=0.55,
          yin_yang=False, yin_low_mult=None):
    """按固定剧本生成 K 线；参数用来故意破坏某一条条件。"""
    bars = []

    def add(o, h, l, c, v):
        bars.append(dict(day="", open=o, high=h, low=l, close=c, volume=v))

    for _ in range(flat):
        add(base, base * 1.02, base * 0.98, base, vol_base)

    if prev_limit:
        # 让涨停日的前一天（T-3）也是涨停，构成连板 → 不是首板
        bars[-1]["open"] = base * 1.02
        bars[-1]["close"] = base * 1.10
        bars[-1]["high"] = base * 1.10

    # ---- T-2 涨停日 ----
    pc = bars[-1]["close"]
    lc = pc * (1.0 + lu_pct)
    if lu_yizi:
        add(lc, lc, lc, lc, vol_base * 1.5)
    else:
        add(pc * 1.01, lc, pc * 0.995, lc, vol_base * 1.5)
    lv = vol_base * 1.5

    # ---- T-1 放量大阳 ----
    bc = lc * (1.0 + big_chg)
    if gap_down_yang:
        # 低开高走但收跌：收 > 开（阳线），但收盘低于涨停日收盘（涨幅为负，假阳线）
        bo = lc * 0.98
        bc = lc * 0.99
        bh = bc * 1.002
        bl = bo * 0.998
    elif big_fake_yang:
        # 高开低走：涨幅够、量够，但收盘 < 开盘，不是阳线
        bo = bc * 1.012
        bh = bo * 1.005
        bl = bc * 0.995
    else:
        # 开盘跳空幅度不超过涨幅的一半，避免小涨幅时开盘价高于收盘价
        bo = lc * (1.0 + min(0.005, big_chg * 0.5))
        bh = bc
        bl = lc * big_low_mult
    add(bo, bh, bl, bc, lv * big_vol_mult)
    bv = lv * big_vol_mult

    # ---- T 缩量阴线 ----
    if yin_yang:
        yo = bc * 0.995
        yc = bc * 1.01
        yh = yc * 1.005
        yl = yo * 0.998
    else:
        yo = bc * yin_open_gap
        yc = bc * (1.0 + yin_chg)
        yh = max(yo, yc) * 1.005
        yl = min(yo, yc) * 0.995
    if yin_low_mult is not None:
        yl = bc * yin_low_mult
    add(yo, yh, yl, yc, bv * yin_vol_mult)

    for i, b in enumerate(bars):
        b["day"] = d(i)
    return bars


def run_case(bars, nmc_yi=80.0, code="600000"):
    symbol = ("sh" if code[0] in ("5", "6") else "sz") + code
    cand = {"code": code, "name": "测试股", "symbol": symbol,
            "nmc_yi": nmc_yi, "nmc_yuan": nmc_yi * 1e4}
    S.fetch_kline = lambda symbol: [dict(b) for b in bars]
    return S.evaluate(cand, AS_OF, {}, threading.Lock())


def main():
    fails = []

    def check(name, cond, detail=""):
        print("  [%s] %s %s" % ("OK  " if cond else "FAIL", name, detail))
        if not cond:
            fails.append(name)

    total = len(S.COND_NAMES)

    print("== 1. 正样本：五条应全部满足 ==")
    r = run_case(build())
    check("score == %d" % total, r is not None and r["score"] == total,
          "" if r is None else "score=%d 未满足=%s" % (r["score"], r["missing"] or "无"))
    if r:
        print("      收 %.2f 涨 %+.2f%% | 涨停 %s(+%.2f%%) | 大阳 %s(+%.2f%%,量 %.2f倍) "
              "| 阴线 量 %.2f倍 | 集中度 %s → %s → %s"
              % (r["close"], r["chg_pct"], r["limit_date"], r["limit_chg_pct"],
                 r["big_date"], r["big_chg_pct"], r["big_vol_ratio"],
                 r["yin_vol_ratio"], r["scr_d2"], r["scr_d1"], r["scr_today"]))

    print("== 2. 股价边界（3 < 股价 < 20） ==")
    for name, kw, want in [
        ("股价 2.93 淘汰", dict(base=2.6), False),
        ("股价 3.38 通过", dict(base=3.0), True),
        ("股价 19.5 通过", dict(base=17.3), True),
        ("股价 20.3 淘汰", dict(base=18.0), False),
    ]:
        rr = run_case(build(**kw))
        check(name, rr is not None and rr["flags"]["股价"] == want,
              "实测 %.2f" % rr["close"] if rr else "")

    print("== 3. 涨停条件（前日首板涨停，非一字板） ==")
    rr = run_case(build(prev_limit=True))
    check("非首板（T-3 也涨停）淘汰", rr is not None and not rr["flags"]["涨停"],
          "" if rr is None else "涨停日=%s" % (rr["limit_date"] or "-"))
    rr = run_case(build(lu_pct=0.09))
    check("主板前日涨幅 9% 不涨停 淘汰", rr is not None and not rr["flags"]["涨停"],
          "" if rr is None else "涨停日涨幅 %s%%" % (rr["limit_chg_pct"] or "-"))
    rr = run_case(build(lu_yizi=True))
    check("一字板 默认淘汰（NOT_YIZI_BAN=True）", rr is not None and not rr["flags"]["涨停"],
          "" if rr is None else "涨停日实体 %s%%" % (rr["limit_body_pct"] or "-"))
    S.NOT_YIZI_BAN = False
    rr = run_case(build(lu_yizi=True))
    check("一字板 关闭 NOT_YIZI_BAN 后通过", rr is not None and rr["flags"]["涨停"],
          "" if rr is None else "涨停日实体 %s%%" % rr["limit_body_pct"])
    S.NOT_YIZI_BAN = True
    rr = run_case(build(lu_pct=0.10, big_chg=0.10))
    check("昨日涨停不算大阳（非涨停口径）", rr is not None and not rr["flags"]["大阳"],
          "" if rr is None else "昨日涨幅 %s%%" % rr["big_chg_pct"])

    print("== 3b. 创业板（300/301，20% 口径） ==")
    rr = run_case(build(lu_pct=0.20, big_chg=0.049), code="300001")
    check("创业板 20% 涨停 + 4.9% 大阳 通过", rr is not None and rr["flags"]["涨停"] and rr["flags"]["大阳"],
          "" if rr is None else "涨停 %s%% 大阳 %s%%" % (rr["limit_chg_pct"], rr["big_chg_pct"]))
    rr = run_case(build(lu_pct=0.12, big_chg=0.06), code="300001")
    check("创业板前日 12% 不算涨停 淘汰", rr is not None and not rr["flags"]["涨停"],
          "" if rr is None else "涨停日涨幅 %s%%" % (rr["limit_chg_pct"] or "-"))
    rr = run_case(build(lu_pct=0.10, big_chg=0.06), code="300001")
    check("创业板前日 10% 不算涨停 淘汰", rr is not None and not rr["flags"]["涨停"],
          "（不能套用主板 9.8% 口径）")
    rr = run_case(build(lu_pct=0.20, big_chg=0.20), code="300001")
    check("创业板昨日 20% 涨停不算大阳 淘汰", rr is not None and not rr["flags"]["大阳"],
          "" if rr is None else "昨日涨幅 %s%%" % rr["big_chg_pct"])
    rr = run_case(build(lu_pct=0.10, big_chg=0.12))
    check("主板昨日 12% 超过 5% 上限 淘汰大阳", rr is not None and not rr["flags"]["大阳"],
          "" if rr is None else "昨日涨幅 %s%%" % rr["big_chg_pct"])
    rr = run_case(build(lu_pct=0.20, big_chg=0.06), code="301001")
    check("创业板 301 开头同样识别", rr is not None and rr["flags"]["涨停"],
          "" if rr is None else "涨停 %s%%" % rr["limit_chg_pct"])
    check("板块判定：600/000/300/301 入选，688/8xx 排除",
          S.is_target_board("600000") and S.is_target_board("000001")
          and S.is_target_board("300001") and S.is_target_board("301001")
          and not S.is_target_board("688001") and not S.is_target_board("830001"),
          "")

    print("== 4. 大阳条件（昨日放量大阳线，0 < 涨幅 ≤ 5%） ==")
    rr = run_case(build(big_chg=0.04))
    check("涨幅 4% 通过", rr is not None and rr["flags"]["大阳"],
          "" if rr is None else "涨幅 %s%% 量比 %s" % (rr["big_chg_pct"], rr["big_vol_ratio"]))
    rr = run_case(build(big_chg=0.005))
    check("涨幅 0.5% 通过（下限不含 0，只要涨幅为正）", rr is not None and rr["flags"]["大阳"],
          "" if rr is None else "涨幅 %s%%" % rr["big_chg_pct"])
    rr = run_case(build(big_chg=0.05))
    check("涨幅 5.0% 通过（上限含边界）", rr is not None and rr["flags"]["大阳"],
          "" if rr is None else "涨幅 %s%%" % rr["big_chg_pct"])
    rr = run_case(build(big_chg=0.055))
    check("涨幅 5.5% 淘汰（超过 5% 上限）", rr is not None and not rr["flags"]["大阳"],
          "" if rr is None else "涨幅 %s%%" % rr["big_chg_pct"])
    rr = run_case(build(gap_down_yang=True))
    check("低开高走但收跌（假阳线，涨幅为负）淘汰", rr is not None and not rr["flags"]["大阳"],
          "" if rr is None else "涨幅 %s%%" % rr["big_chg_pct"])
    rr = run_case(build(big_vol_mult=1.4))
    check("量 1.4 倍 淘汰", rr is not None and not rr["flags"]["大阳"],
          "" if rr is None else "量比 %s" % rr["big_vol_ratio"])
    rr = run_case(build(big_vol_mult=1.5))
    check("量 1.5 倍 通过", rr is not None and rr["flags"]["大阳"],
          "" if rr is None else "量比 %s" % rr["big_vol_ratio"])
    rr = run_case(build(big_fake_yang=True))
    check("高开低走（收<开）不算阳线 淘汰", rr is not None and not rr["flags"]["大阳"],
          "" if rr is None else "涨幅 %s%%" % rr["big_chg_pct"])

    print("== 5. 阴线条件（今日缩量阴线） ==")
    rr = run_case(build(yin_yang=True))
    check("今日阳线（收>开）淘汰", rr is not None and not rr["flags"]["阴线"],
          "" if rr is None else "今日量比 %s" % rr["yin_vol_ratio"])
    rr = run_case(build(yin_vol_mult=1.2))
    check("今日放量（1.2 倍）淘汰", rr is not None and not rr["flags"]["阴线"],
          "" if rr is None else "今日量比 %s" % rr["yin_vol_ratio"])
    rr = run_case(build(yin_vol_mult=1.0))
    check("今日平量（=1.0 倍）淘汰", rr is not None and not rr["flags"]["阴线"],
          "" if rr is None else "今日量比 %s" % rr["yin_vol_ratio"])
    rr = run_case(build(yin_open_gap=1.02, yin_chg=0.008))
    check("高开低走但收涨（收<开）通过", rr is not None and rr["flags"]["阴线"],
          "" if rr is None else "收 %.2f 涨 %+.2f%%" % (rr["close"], rr["chg_pct"]))

    print("== 6. 筹码条件（集中度连续 3 日递减） ==")
    rr = run_case(build(yin_low_mult=0.93))
    check("今日放宽带 → 集中度回升 淘汰", rr is not None and not rr["flags"]["筹码"],
          "" if rr is None else "集中度 %s → %s → %s"
          % (rr["scr_d2"], rr["scr_d1"], rr["scr_today"]))
    rr = run_case(build(big_low_mult=0.90))
    check("昨日放宽带（昨日>前日）淘汰", rr is not None and not rr["flags"]["筹码"],
          "" if rr is None else "集中度 %s → %s → %s"
          % (rr["scr_d2"], rr["scr_d1"], rr["scr_today"]))
    rr = run_case(build())
    check("三天振幅逐日收窄 → 集中度递减 通过", rr is not None and rr["flags"]["筹码"],
          "" if rr is None else "集中度 %s → %s → %s"
          % (rr["scr_d2"], rr["scr_d1"], rr["scr_today"]))

    print("== 7. 筹码分布计算 ==")
    chips = [0.0, 0.0, 1.0, 2.0, 1.0, 0.0]
    scr, p5, p95 = S._scr(chips, 10.0, 0.5)
    check("P5 < P95", p5 < p95, "P5=%.2f P95=%.2f" % (p5, p95))
    check("集中度在 (0,100) 内", 0 < scr < 100, "SCR=%.2f" % scr)
    wide = [0.2] * 12
    scr2, _, _ = S._scr(wide, 10.0, 0.5)
    check("分布越宽 集中度越大", scr2 > scr, "宽 %.2f > 窄 %.2f" % (scr2, scr))

    print()
    if fails:
        print("自检失败 %d 项：%s" % (len(fails), "、".join(fails)))
        return 1
    print("自检全部通过。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
