package com.example.stockscreen

import org.json.JSONArray
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * 沪深主板「首板涨停 → 放量大阳 → 缩量阴线 → 筹码逐日收敛」筛选逻辑。
 *
 * 五条信号条件（同时满足才算命中），T 为基准日（最新交易日）：
 *   0 市场：沪深主板（沪 600/601/603/605，深 000/001/002）+ 创业板（300/301），剔除 ST
 *   1 股价：3 元 < 收盘价 < 20 元
 *   2 涨停：前日（T-2）首板涨停 —— 主板 >= 9.8% / 创业板 >= 19.8%，T-3 不是涨停，
 *     且非一字板（盘中打开过）
 *   3 大阳：昨日（T-1）放量大阳线 —— 阳线（收>开）、涨幅 0 < 涨幅 <= 5%、非涨停、
 *     量 >= 涨停日 1.5 倍
 *   4 阴线：今日（T）缩量阴线 —— 阴线（收<开）、成交量 < 昨日
 *   5 筹码：最近 3 个交易日筹码集中度逐日递减 —— 今日 < 昨日 < 前日（涨停日）
 *
 * 与 PC 版 pc/screen.py 的口径完全一致，包含 CYQ 筹码分布模型。
 */
object StockScreen {

    // ===== 可配置参数 =====
    const val PRICE_MIN = 3.0
    const val PRICE_MAX = 20.0
    const val LIMIT_UP_PCT = 0.098
    /** 创业板 20% 口径 */
    const val LIMIT_UP_PCT_CYB = 0.198
    /** 首板：涨停日 T-2 的前一交易日 T-3 不能再是涨停 */
    const val FIRST_BOARD = true
    /** 一字板：T-2 不能开盘即封死、全天不打开 */
    const val NOT_YIZI_BAN = true
    /** 最低价与收盘价的落差小于这个百分比 → 判为一字板 */
    const val YIZI_TOL_PCT = 0.2
    /** 昨日大阳线涨幅下限（不含）：涨幅必须 > 0，排除低开高走收跌的假阳线 */
    const val BIG_YANG_MIN_PCT = 0.0
    /** 昨日大阳线涨幅上限（含）：涨幅 <= 5% */
    const val BIG_YANG_MAX_PCT = 0.05
    /** 昨日量能下限：昨日成交量 >= 涨停日成交量 × 1.5 */
    const val BIG_YANG_VOL_RATIO = 1.5
    /** 昨日不能是涨停（避免连板混入） */
    const val BIG_YANG_NOT_LIMIT_UP = true
    /** 要求今日缩量 */
    const val YIN_REQUIRE_SHRINK = true
    /** 今日量 / 昨日量 必须严格小于该值 */
    const val YIN_VOL_RATIO = 1.0
    const val CYQ_WINDOW = 90
    const val CYQ_BINS = 120
    const val CYQ_DECAY = 1.0
    /** 最近 N 个交易日集中度逐日递减 */
    const val CHIP_DECREASE_DAYS = 3
    const val MIN_BARS = 120
    const val K_FETCH_DAYS = 320
    const val THREADS = 4
    private const val EPS = 1e-9

    private val SH_MAIN = listOf("600", "601", "603", "605")
    private val SZ_MAIN = listOf("000", "001", "002")
    private val CYB_MAIN = listOf("300", "301")
    private val EXCLUDE_NAME = listOf("ST", "退")
    private val COND_NAMES = listOf("股价", "涨停", "大阳", "阴线", "筹码")

    private const val KLINE_URL = "https://quotes.sina.cn/cn/api/json_v2.php/CN_MarketData.getKLineData"
    private const val LIST_URL = "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php/Market_Center.getHQNodeData"
    private const val COUNT_URL = "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php/Market_Center.getHQNodeStockCount"
    private const val REF = "https://finance.sina.com.cn"

    data class Stock(val code: String, val name: String, val symbol: String,
                     val nmcYi: Double, val nmcYuan: Double)

    data class Row(
        val code: String, val name: String, val baseDate: String,
        val close: Double, val chgPct: Double, val nmcYi: Double,
        val limitDate: String, val limitChgPct: Double, val limitBodyPct: Double,
        val bigDate: String, val bigChgPct: Double, val bigVolRatio: Double,
        val yinDate: String, val yinVolRatio: Double,
        val scrD2: Double, val scrD1: Double, val scrToday: Double,
        val scrDelta: Double, val scrP5: Double, val scrP95: Double,
        val score: Int, val missing: String, val firstFail: Int
    )

    internal data class Bar(val day: String, val open: Double, val high: Double,
                            val low: Double, val close: Double, val volume: Double)

    private data class BigInfo(val ok: Boolean, val date: String,
                               val chgPct: Double, val volRatio: Double)

    private data class YinInfo(val ok: Boolean, val date: String, val volRatio: Double)

    private class ChipHist(val scr: List<Double>, val p5: Double, val p95: Double)

    interface Listener {
        fun onState(state: String)
        fun onProgress(done: Int, total: Int, hits: Int)
        fun onResult(hits: List<Row>, funnel: IntArray, entered: Int, error: String?)
        fun onFinish()
    }

    fun run(asOf: String, listener: Listener) {
        Thread {
            try {
                listener.onState("正在获取沪深 A 股列表…")
                val stocks = fetchStockList { s -> listener.onState(s) }
                listener.onState("初筛剩余 ${stocks.size} 只，开始拉取日 K 并计算筹码…")
                if (stocks.isEmpty()) {
                    listener.onResult(emptyList(), IntArray(COND_NAMES.size), 0, null)
                    return@Thread
                }
                val total = stocks.size
                val done = AtomicInteger(0)
                val hitCount = AtomicInteger(0)
                val rows = Collections.synchronizedList(ArrayList<Row>())
                val failFirst = FailCounter()
                val pool = Executors.newFixedThreadPool(THREADS)
                try {
                    val futures = ArrayList<java.util.concurrent.Future<*>>()
                    for (i in 0 until minOf(THREADS, total)) {
                        futures.add(pool.submit {
                            while (true) {
                                val idx = done.getAndIncrement()
                                if (idx >= total) break
                                val row = try { evaluate(stocks[idx], asOf) } catch (e: Exception) { null }
                                if (row != null) {
                                    rows.add(row)
                                    failFirst.inc(row.firstFail)
                                    if (row.score == COND_NAMES.size) hitCount.incrementAndGet()
                                }
                                listener.onProgress(minOf(done.get(), total), total, hitCount.get())
                                Thread.sleep(60)
                            }
                        })
                    }
                    for (f in futures) f.get()
                } finally {
                    pool.shutdown()
                }
                val hits = rows.filter { it.score == COND_NAMES.size }
                    .sortedWith(compareBy<Row> { it.chgPct }.thenBy { it.code })
                listener.onResult(hits, failFirst.prefix(), rows.size, null)
            } catch (e: Exception) {
                listener.onResult(emptyList(), IntArray(COND_NAMES.size), 0,
                    e.message ?: "unknown error")
            } finally {
                listener.onFinish()
            }
        }.start()
    }

    /** 统计每行「第几条开始不满足」，用于漏斗。 */
    private class FailCounter {
        private val arr = IntArray(COND_NAMES.size + 1)
        @Synchronized fun inc(i: Int) { arr[i] = arr[i] + 1 }
        @Synchronized fun prefix(): IntArray {
            val out = IntArray(COND_NAMES.size)
            for (i in out.indices) {
                var c = 0
                for (j in (i + 1)..COND_NAMES.size) c += arr[j]
                out[i] = c
            }
            return out
        }
    }

    // ===== 单只股票判定 =====

    private fun evaluate(c: Stock, asOf: String): Row? {
        val bars = fetchKline(c.symbol)
        if (bars.isEmpty()) return null
        return evaluateBars(c, bars, asOf)
    }

    /** 用给定 K 线判定一只股票（与 PC 版 evaluate 口径一致，供单元测试直接调用）。 */
    internal fun evaluateBars(c: Stock, barsIn: List<Bar>, asOf: String): Row? {
        var bars = barsIn
        val floatShares = if (bars.last().close > 0) c.nmcYuan / bars.last().close else 0.0
        bars = bars.filter { it.day <= asOf }
        bars = dropIncompleteToday(bars, asOf)
        if (bars.size < MIN_BARS) return null

        val n = bars.size
        val close = bars[n - 1].close
        if (bars[n - 1].volume <= 0.0 || close <= 0.0) return null

        // 1 股价
        val okPrice = close > PRICE_MIN + EPS && close < PRICE_MAX - EPS

        // 2 前日首板涨停
        val thr = limitUpThreshold(c.code)      // 主板 9.8% / 创业板 19.8%
        val t = firstBoardLimitUpIndex(bars, thr)
        val okLimit = t >= 0

        // 3 昨日放量大阳线
        val big = checkBigYang(bars, thr)
        val okBig = big != null && big.ok

        // 4 今日缩量阴线
        val yin = checkYin(bars)
        val okYin = yin != null && yin.ok

        // 5 筹码集中度连续递减
        val chip = checkChipDecreasing(bars, floatShares)
        val okChip = chip[0] > 0.5
        val scrToday = chip[1]
        val scrPrev = chip[2]
        val scrPrev2 = chip[3]
        val p5 = chip[4]
        val p95 = chip[5]

        val flags = booleanArrayOf(okPrice, okLimit, okBig, okYin, okChip)
        val score = flags.count { it }
        val missing = COND_NAMES.filterIndexed { i, _ -> !flags[i] }.joinToString("/")
        val firstFail = flags.indexOfFirst { !it }.let { if (it < 0) COND_NAMES.size else it }

        val prevClose = bars[n - 2].close
        val chg = if (prevClose > 0) (close - prevClose) / prevClose * 100.0 else 0.0

        var limitChgPct = 0.0
        var limitBodyPct = 0.0
        if (t >= 0) {
            val ltPrev = bars[t - 1].close
            if (ltPrev > 0) limitChgPct = round2((bars[t].close - ltPrev) / ltPrev * 100.0)
            if (bars[t].close > 0)
                limitBodyPct = round2((bars[t].close - bars[t].low) / bars[t].close * 100.0)
        }

        return Row(
            code = c.code, name = c.name, baseDate = bars[n - 1].day,
            close = round2(close), chgPct = round2(chg), nmcYi = c.nmcYi,
            limitDate = if (t >= 0) bars[t].day else "",
            limitChgPct = limitChgPct,
            limitBodyPct = limitBodyPct,
            bigDate = big?.date ?: "",
            bigChgPct = if (big != null) round2(big.chgPct) else 0.0,
            bigVolRatio = if (big != null) round2(big.volRatio) else 0.0,
            yinDate = yin?.date ?: "",
            yinVolRatio = if (yin != null) round2(yin.volRatio) else 0.0,
            scrD2 = if (scrPrev2.isNaN()) 0.0 else round2(scrPrev2),
            scrD1 = if (scrPrev.isNaN()) 0.0 else round2(scrPrev),
            scrToday = if (scrToday.isNaN()) 0.0 else round2(scrToday),
            scrDelta = if (scrToday.isNaN() || scrPrev.isNaN()) 0.0 else round2(scrToday - scrPrev),
            scrP5 = if (p5.isNaN()) 0.0 else round2(p5),
            scrP95 = if (p95.isNaN()) 0.0 else round2(p95),
            score = score, missing = missing, firstFail = firstFail
        )
    }

    // ===== 条件 2：前日（T-2）首板涨停 =====

    private fun isLimitUp(bars: List<Bar>, i: Int, thr: Double): Boolean {
        if (i < 1) return false
        val prev = bars[i - 1].close
        if (prev <= 0) return false
        return (bars[i].close - prev) / prev >= thr
    }

    /** 一字板：开盘即封死涨停、全天不打开 → 最低价 == 收盘价。 */
    private fun isYiziBan(bars: List<Bar>, i: Int): Boolean {
        val b = bars[i]
        if (b.close <= 0) return false
        return (b.close - b.low) / b.close * 100.0 < YIZI_TOL_PCT
    }

    /**
     * 前日（T-2）必须是首板涨停：
     *   · T-2 涨停（thr：主板 9.8% / 创业板 19.8%）
     *   · T-3 不是涨停（首板）
     *   · NOT_YIZI_BAN 开启时，T-2 不能是一字板
     * 返回 T-2 的下标；不满足返回 -1。
     */
    private fun firstBoardLimitUpIndex(bars: List<Bar>, thr: Double): Int {
        val n = bars.size
        val t = n - 3
        if (t < 1) return -1
        if (!isLimitUp(bars, t, thr)) return -1
        if (FIRST_BOARD && isLimitUp(bars, t - 1, thr)) return -1
        if (NOT_YIZI_BAN && isYiziBan(bars, t)) return -1
        return t
    }

    // ===== 条件 3：昨日（T-1）放量大阳线 =====

    private fun checkBigYang(bars: List<Bar>, thr: Double): BigInfo? {
        val n = bars.size
        val i = n - 2
        if (i < 1) return null
        val b = bars[i]
        val prev = bars[i - 1]
        if (prev.close <= 0 || prev.volume <= 0) return null
        val chg = (b.close - prev.close) / prev.close
        val volRatio = b.volume / prev.volume
        var ok = true
        if (b.close <= b.open) ok = false                                   // 不是阳线
        if (chg <= BIG_YANG_MIN_PCT + EPS) ok = false                       // 涨幅不为正（假阳线）
        if (chg > BIG_YANG_MAX_PCT + EPS) ok = false                        // 涨幅超过 5%
        if (BIG_YANG_NOT_LIMIT_UP && chg >= thr) ok = false                 // 昨日涨停不算大阳线
        if (volRatio + EPS < BIG_YANG_VOL_RATIO) ok = false                 // 量能不足
        return BigInfo(ok, b.day, chg * 100.0, volRatio)
    }

    // ===== 条件 4：今日（T）缩量阴线 =====

    private fun checkYin(bars: List<Bar>): YinInfo? {
        val n = bars.size
        val i = n - 1
        if (i < 1) return null
        val b = bars[i]
        val prev = bars[i - 1]
        if (prev.volume <= 0) return null
        val volRatio = b.volume / prev.volume
        var ok = true
        if (b.close >= b.open) ok = false                                   // 不是阴线
        if (YIN_REQUIRE_SHRINK && !(volRatio < YIN_VOL_RATIO)) ok = false   // 没有缩量
        return YinInfo(ok, b.day, volRatio)
    }

    // ===== 条件 5：筹码集中度（CYQ） =====

    /**
     * 最近 CHIP_DECREASE_DAYS 个交易日集中度逐日递减（今日 < 昨日 < 前日）。
     * 返回 [是否满足(1/0), 今日, 昨日, 前日, 今日P5, 今日P95]，无法计算为 NaN。
     */
    private fun checkChipDecreasing(bars: List<Bar>, floatShares: Double): DoubleArray {
        val h = chipHistory(bars, floatShares)
        val hist = h.scr
        val need = max(CHIP_DECREASE_DAYS, 1)
        val tail = if (hist.size >= need) hist.subList(hist.size - need, hist.size) else emptyList()
        var ok = tail.size == need && tail.none { it.isNaN() }
        if (ok) {
            for (k in 1 until need) {
                if (!(tail[k] < tail[k - 1] - EPS)) { ok = false; break }
            }
        }
        val today = if (hist.size >= 1) hist[hist.size - 1] else Double.NaN
        val prev = if (hist.size >= 2) hist[hist.size - 2] else Double.NaN
        val prev2 = if (hist.size >= 3) hist[hist.size - 3] else Double.NaN
        return doubleArrayOf(
            if (ok) 1.0 else 0.0,
            today, prev, prev2, h.p5, h.p95
        )
    }

    /**
     * 从窗口起点逐日迭代筹码分布（三角形分布 + 换手衰减），
     * 返回窗口内每日集中度列表（含 NaN 表示该日无法计算）与今日 P5/P95。
     */
    private fun chipHistory(bars: List<Bar>, floatShares: Double): ChipHist {
        val n = bars.size
        if (floatShares <= 0 || n < 1) return ChipHist(emptyList(), Double.NaN, Double.NaN)
        val start = max(0, n - CYQ_WINDOW)
        var pmin = Double.MAX_VALUE
        var pmax = -Double.MAX_VALUE
        for (k in start until n) {
            if (bars[k].low < pmin) pmin = bars[k].low
            if (bars[k].high > pmax) pmax = bars[k].high
        }
        if (pmax <= pmin) return ChipHist(emptyList(), Double.NaN, Double.NaN)
        val bins = CYQ_BINS
        val step = (pmax - pmin) / bins
        val chips = DoubleArray(bins)
        var initialized = false
        val hist = ArrayList<Double>(n - start)
        var curP5 = Double.NaN
        var curP95 = Double.NaN

        for (idx in start until n) {
            val b = bars[idx]
            var tr = b.volume / floatShares
            tr = min(max(tr, 0.0), 0.95)
            if (initialized) {
                val keep = max(0.0, 1.0 - tr * CYQ_DECAY)
                if (keep < 1.0) for (j in chips.indices) chips[j] *= keep
            }
            if (tr > 0) {
                val peak = (b.high + b.low + b.close) / 3.0
                addTriangle(chips, bins, step, pmin, b.low, b.high, peak, tr)
                initialized = true
            }
            val r = scrOf(chips, pmin, step)
            if (r == null) {
                hist.add(Double.NaN)
                curP5 = Double.NaN
                curP95 = Double.NaN
            } else {
                hist.add(r[0])
                curP5 = r[1]
                curP95 = r[2]
            }
        }
        return ChipHist(hist, curP5, curP95)
    }

    private fun addTriangle(chips: DoubleArray, bins: Int, step: Double, pmin: Double,
                            lo: Double, hi: Double, peakRaw: Double, amount: Double) {
        if (hi <= lo) {
            val idx = min(max(((lo - pmin) / step).toInt(), 0), bins - 1)
            chips[idx] += amount
            return
        }
        val i0 = min(max(((lo - pmin) / step).toInt(), 0), bins - 1)
        val i1 = min(max(((hi - pmin) / step).toInt(), 0), bins - 1)
        if (i1 <= i0) {
            chips[i0] += amount
            return
        }
        val peak = min(max(peakRaw, lo), hi)
        val left = max(peak - lo, 1e-9)
        val right = max(hi - peak, 1e-9)
        var total = 0.0
        val ws = DoubleArray(i1 - i0 + 1)
        for (j in i0..i1) {
            val price = pmin + (j + 0.5) * step
            val w = if (price <= peak) (price - lo) / left else (hi - price) / right
            ws[j - i0] = max(w, 0.0)
            total += ws[j - i0]
        }
        if (total <= 0) {
            chips[i0] += amount
            return
        }
        for (j in i0..i1) chips[j] += amount * ws[j - i0] / total
    }

    /** 集中度 = (P95-P5)/(P95+P5)*100，分位数在档内线性插值。 */
    private fun scrOf(chips: DoubleArray, pmin: Double, step: Double): DoubleArray? {
        var total = 0.0
        for (c in chips) total += c
        if (total <= 0) return null
        val t5 = total * 0.05
        val t95 = total * 0.95
        var acc = 0.0
        var p5 = Double.NaN
        var p95 = Double.NaN
        for (j in chips.indices) {
            val c = chips[j]
            if (c <= 0) continue
            val lo = pmin + j * step
            val nxt = acc + c
            if (p5.isNaN() && nxt >= t5) p5 = lo + (t5 - acc) / c * step
            if (nxt >= t95) {
                p95 = lo + (t95 - acc) / c * step
                break
            }
            acc = nxt
        }
        if (p5.isNaN() || p95.isNaN() || p5 + p95 <= 0) return null
        return doubleArrayOf((p95 - p5) / (p95 + p5) * 100.0, p5, p95)
    }

    private fun dropIncompleteToday(bars: List<Bar>, asOf: String): List<Bar> {
        if (bars.isEmpty()) return bars
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
        val now = java.util.Date()
        val today = fmt.format(now).substring(0, 10)
        val hm = fmt.format(now).substring(11)
        if (bars.last().day != today || asOf < today) return bars
        if (hm < "15:05") return bars.dropLast(1)
        return bars
    }

    // ===== 拉取 =====

    private fun fetchStockList(onState: (String) -> Unit): List<Stock> {
        val total = getTotalCount()
        onState("列表总数约 $total 只，正在分页获取…")
        val out = ArrayList<Stock>()
        var page = 1
        while (out.size < total) {
            val url = "$LIST_URL?${qs(mapOf("page" to page, "num" to 100, "sort" to "symbol", "asc" to 1, "node" to "hs_a"))}"
            val text = HttpUtil.get(url, REF)
            val arr = try { JSONArray(text) } catch (e: Exception) { JSONArray() }
            if (arr.length() == 0) break
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val code = o.optString("code")
                val name = o.optString("name")
                val nmc = o.optDouble("nmc", 0.0)   // 万元
                if ((isMainBoard(code) || isCyb(code)) && !isExcluded(name) && nmc > 0) {
                    out.add(Stock(code, name, toSymbol(code), round2(nmc / 10000.0), nmc * 10000.0))
                }
            }
            if (arr.length() < 100) break
            page++
            Thread.sleep(80)
        }
        return out
    }

    private fun getTotalCount(): Int = try {
        HttpUtil.get("$COUNT_URL?${qs(mapOf("node" to "hs_a"))}", REF).trim().toIntOrNull() ?: 6000
    } catch (e: Exception) {
        6000
    }

    private fun fetchKline(symbol: String): List<Bar> {
        val url = "$KLINE_URL?${qs(mapOf("symbol" to symbol, "scale" to 240, "ma" to "no", "datalen" to K_FETCH_DAYS))}"
        val text = HttpUtil.get(url, null)
        val arr = try { JSONArray(text) } catch (e: Exception) { JSONArray() }
        val bars = ArrayList<Bar>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val day = o.optString("day").trim().substringBefore(" ")
            val c = o.optDouble("close", Double.NaN)
            if (day.isEmpty() || c.isNaN() || c <= 0) continue
            bars.add(
                Bar(day, o.optDouble("open", c), o.optDouble("high", c),
                    o.optDouble("low", c), c, o.optDouble("volume", 0.0))
            )
        }
        bars.sortBy { it.day }
        return bars
    }

    // ===== 工具 =====

    private fun isMainBoard(code: String): Boolean {
        if (!Regex("""^\d{6}$""").matches(code)) return false
        return SH_MAIN.any { code.startsWith(it) } || SZ_MAIN.any { code.startsWith(it) }
    }

    /** 创业板：300 / 301 开头（20% 涨跌幅）。 */
    private fun isCyb(code: String): Boolean {
        if (!Regex("""^\d{6}$""").matches(code)) return false
        return CYB_MAIN.any { code.startsWith(it) }
    }

    /** 该板块的涨停涨幅阈值：创业板 20% 口径，主板 10% 口径。 */
    private fun limitUpThreshold(code: String): Double =
        if (isCyb(code)) LIMIT_UP_PCT_CYB else LIMIT_UP_PCT

    private fun isExcluded(name: String): Boolean {
        val up = name.uppercase().replace(" ", "")
        return EXCLUDE_NAME.any { up.contains(it) }
    }

    private fun toSymbol(code: String): String =
        if (code.firstOrNull()?.let { it in '5'..'6' } == true) "sh$code" else "sz$code"

    private fun qs(obj: Map<String, Any?>): String =
        obj.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value?.toString() ?: "", "UTF-8")
        }

    private fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0
}
