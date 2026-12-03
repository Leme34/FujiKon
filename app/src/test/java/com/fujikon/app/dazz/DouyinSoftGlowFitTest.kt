package com.fujikon.app.dazz

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 用「原片 21430.mp4 — 抖音柔光成片 41399.mp4」配对帧反推的样本，验证当前
 * SOFT_GLOW LUT 套到原片上是否逼近抖音成片。
 *
 * 样本由 Python 相位相关配准后导出，放在 test/resources/douyin_softglow_samples.csv。
 * 这里量测 RMSE，并与「无滤镜基线」比较，确认滤镜确实朝成片方向收敛。
 *
 * 收敛轨迹：无滤镜基线 20.32 → 1.6.104 首轮拟合 12.38 → 1.6.105 残差归因
 * （蓝色区偏亮、暖黄区提红不足）后全参数二次拟合 9.25。
 */
class DouyinSoftGlowFitTest {

    @Test
    fun lutMatchesDouyinProcessedFrames() {
        val csv = File("src/test/resources/douyin_softglow_samples.csv")
        assertTrue("配对样本应存在", csv.exists())
        val lut = DazzFilmLut.get(DazzFilmLut.LOOK_SOFT_GLOW)!!
        val sampler = DazzFilmLut.sampler(DazzFilmLut.LOOK_SOFT_GLOW)!!

        var baseSq = 0.0
        var fitSq = 0.0
        var n = 0
        csv.readLines().drop(1).forEach { line ->
            val p = line.split(',')
            if (p.size != 6) return@forEach
            val r = p[0].toInt(); val g = p[1].toInt(); val b = p[2].toInt()
            val er = p[3].toInt(); val eg = p[4].toInt(); val eb = p[5].toInt()
            val out = sampler.sample(r, g, b)
            val or = (out shr 16) and 0xFF
            val og = (out shr 8) and 0xFF
            val ob = out and 0xFF
            baseSq += (r - er).toDouble() * (r - er) +
                (g - eg).toDouble() * (g - eg) + (b - eb).toDouble() * (b - eb)
            fitSq += (or - er).toDouble() * (or - er) +
                (og - eg).toDouble() * (og - eg) + (ob - eb).toDouble() * (ob - eb)
            n++
        }
        val baseRmse = kotlin.math.sqrt(baseSq / (n * 3))
        val fitRmse = kotlin.math.sqrt(fitSq / (n * 3))
        println("FIT baseRmse=$baseRmse fitRmse=$fitRmse n=$n")
        assertTrue("样本数应充足", n > 10000)
        assertTrue("柔光 LUT 应明显逼近抖音成片（base=$baseRmse fit=$fitRmse）", fitRmse < baseRmse - 3)
        // 1.6.105 二次精标后 fitRmse≈9.25；锁住不再回退到 1.6.104 的 12.38 水平。
        assertTrue("柔光 LUT 应保持 1.6.105 精标精度（fit=$fitRmse，应<11）", fitRmse < 11.0)
    }
}
