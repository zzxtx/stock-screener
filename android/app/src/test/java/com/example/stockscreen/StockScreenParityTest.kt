package com.example.stockscreen

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * 两端算法一致性测试：
 * fixture.json 由 tools/gen_fixture.py 调用 PC 端 pc/screen.py 的 evaluate() 生成：
 * 24 只真实股票（含 6 只创业板）× 3 个基准日（12-04 / 12-14 / 12-15）= 72 个用例；
 * 这里用同一份 K 线跑 Kotlin 的 evaluateBars()，逐字段比对。
 *
 * 运行：gradlew testDebugUnitTest
 */
class StockScreenParityTest {

    private fun loadFixture(): JSONArray {
        val stream = javaClass.classLoader!!.getResourceAsStream("fixture.json")
        assertNotNull("fixture.json not found in test resources", stream)
        val text = stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
        return JSONArray(text)
    }

    @Test
    fun matchesPcReference() {
        val arr = loadFixture()
        assertEquals("fixture case count", 72, arr.length())

        var checked = 0
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val s = item.getJSONObject("stock")
            val stock = StockScreen.Stock(
                code = s.getString("code"),
                name = s.getString("name"),
                symbol = s.getString("symbol"),
                nmcYi = s.getDouble("nmc_yi"),
                nmcYuan = s.getDouble("nmc_yuan")
            )
            val barsArr = item.getJSONArray("bars")
            val bars = ArrayList<StockScreen.Bar>(barsArr.length())
            for (j in 0 until barsArr.length()) {
                val b = barsArr.getJSONObject(j)
                bars.add(
                    StockScreen.Bar(
                        day = b.getString("day"),
                        open = b.getDouble("open"),
                        high = b.getDouble("high"),
                        low = b.getDouble("low"),
                        close = b.getDouble("close"),
                        volume = b.getDouble("volume")
                    )
                )
            }
            val asOf = item.getString("asOf")
            val exp = item.getJSONObject("expect")
            val ctx = "${stock.code} $asOf"

            val row = StockScreen.evaluateBars(stock, bars, asOf)
            assertNotNull("$ctx: evaluateBars returned null", row)
            row!!

            assertEquals("$ctx baseDate", exp.getString("base_date"), row.baseDate)
            assertEquals("$ctx limitDate", exp.getString("limit_date"), row.limitDate)
            assertEquals("$ctx bigDate", exp.getString("big_date"), row.bigDate)
            assertEquals("$ctx yinDate", exp.getString("yin_date"), row.yinDate)
            assertEquals("$ctx missing", exp.getString("missing"), row.missing)
            assertEquals("$ctx score", exp.getInt("score"), row.score)

            fun num(name: String, key: String, got: Double) {
                val want = exp.getDouble(key)
                val diff = Math.abs(want - got)
                if (diff > 0.011) {
                    throw AssertionError("$ctx $name: pc=$want kotlin=$got diff=$diff")
                }
            }
            num("close", "close", row.close)
            num("chgPct", "chg_pct", row.chgPct)
            num("nmcYi", "nmc_yi", row.nmcYi)
            num("limitChgPct", "limit_chg_pct", row.limitChgPct)
            num("limitBodyPct", "limit_body_pct", row.limitBodyPct)
            num("bigChgPct", "big_chg_pct", row.bigChgPct)
            num("bigVolRatio", "big_vol_ratio", row.bigVolRatio)
            num("yinVolRatio", "yin_vol_ratio", row.yinVolRatio)
            num("scrD2", "scr_d2", row.scrD2)
            num("scrD1", "scr_d1", row.scrD1)
            num("scrToday", "scr_today", row.scrToday)
            num("scrDelta", "scr_delta", row.scrDelta)
            num("scrP5", "scr_p5", row.scrP5)
            num("scrP95", "scr_p95", row.scrP95)

            // 命中用例必须两端一致：放量阳线口径下 8 例（主板 + 创业板，含 12-04 两只 20% 涨停创业板）
            if (exp.getInt("score") == 5) {
                checked++
            }
        }
        assertEquals("hit cases in fixture", 8, checked)
    }
}
