package com.wangzan101.mika.core.vision

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 一张 0–255 的灰度图，行优先。
 *
 * 模板匹配只看亮度：屏上认的是形状，颜色会被主题、深色模式、蒙层改掉，灰度反而稳定。
 * 画面由端口缩到长边 [GRAY_MAX_SIDE] 以内再进来，匹配的耗时与手机分辨率无关。
 */
class GrayImage(val width: Int, val height: Int, val luma: ByteArray) {
    init {
        require(width > 0 && height > 0) { "empty image" }
        require(luma.size == width * height) { "luma size ${luma.size} != ${width}x$height" }
    }

    operator fun get(x: Int, y: Int): Int = luma[y * width + x].toInt() and 0xFF

    companion object {
        /** 送进匹配的画面长边上限。1080p 缩到 720 仍保留足够细节，单帧匹配在几十毫秒量级。 */
        const val GRAY_MAX_SIDE = 720
    }
}

/** 一次命中的框（工作图像素，不是屏幕像素）。[score] 是零均值归一化互相关，1.0 表示完全一致。 */
data class TemplateHit(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val score: Double,
    val scale: Double,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

/**
 * 匹配参数。
 *
 * [scales] 是**绝对倍数**：1.0 表示模板按原像素大小找。调用方负责把「模板采集时的屏宽」换成倍数
 * （见 `ScreenTemplate.scalesFor`），这里不猜设备。
 */
data class TemplateOptions(
    val threshold: Double = 0.86,
    /** 搜索区间的上下边界，按画面高度的 0–1 比例；用来跳过状态栏、底部导航。 */
    val regionTop: Double = 0.0,
    val regionBottom: Double = 1.0,
    val maxResults: Int = 8,
    val scales: List<Double> = listOf(1.0),
)

/**
 * 灰度模板匹配。三层，复杂度与模板面积基本无关：
 *
 * 1. **粗筛**：把画面和模板都压成 8×8 的格均值（零均值、单位化），在步长 [coarseStep] 的网格上
 *    算相关系数。这一步只回答「像不像」，给出的位置误差不超过一个步长。
 * 2. **细化**：在粗筛候选的邻域里以 1 像素步长再算一遍同一个 8×8 描述子，取最优位置。
 * 3. **定分**：在最优位置附近 ±2 像素内算逐像素 ZNCC，得到可用于阈值判断的分数。
 *
 * 只做灰度、不做旋转：手机截图里同一个控件不会转。多尺度由调用方给，常见是「模板采集屏宽 / 当前屏宽」
 * 上下浮动 12%。
 */
object TemplateMatcher {

    private const val DESCRIPTOR = 8
    private const val MIN_SIDE = 8
    private const val MAX_SIDE = 512
    private const val COARSE_MARGIN = 0.22

    fun find(screen: GrayImage, template: GrayImage, options: TemplateOptions = TemplateOptions()): List<TemplateHit> {
        if (template.width < MIN_SIDE || template.height < MIN_SIDE) return emptyList()
        if (template.width > screen.width || template.height > screen.height) return emptyList()

        val top = (screen.height * options.regionTop.coerceIn(0.0, 1.0)).toInt().coerceIn(0, screen.height - 1)
        val bottom = (screen.height * options.regionBottom.coerceIn(0.0, 1.0)).toInt().coerceIn(top + 1, screen.height)
        if (bottom - top < MIN_SIDE) return emptyList()

        val integral = Integral(screen)
        val threshold = options.threshold.coerceIn(0.2, 0.999)
        val coarseGate = (threshold - COARSE_MARGIN).coerceAtLeast(0.1)
        val scales = options.scales.asSequence()
            .filter { it.isFinite() && it > 0.05 }
            .map { it.coerceIn(0.1, 4.0) }
            .distinctBy { (it * 1000).toInt() }
            .toList()
        if (scales.isEmpty()) return emptyList()

        val raw = ArrayList<Scored>(scales.size * options.maxResults.coerceIn(1, 16))
        for (scale in scales) {
            val tw = (template.width * scale).toInt()
            val th = (template.height * scale).toInt()
            if (tw < MIN_SIDE || th < MIN_SIDE || tw > screen.width || th > screen.height || th > bottom - top) continue
            val scaled = resample(template, tw, th)
            val tplDescriptor = descriptorOf(scaled, DESCRIPTOR) ?: continue
            val tplSum = scaled.sumLuma()
            val tplSquare = scaled.sumSquare()

            val coarseStep = coarseStep(tw, th)
            val candidates = coarse(screen, integral, tw, th, top, bottom, coarseStep, tplDescriptor, coarseGate)
            if (candidates.isEmpty()) continue

            for (candidate in candidates) {
                val fine = fine(screen, integral, tw, th, candidate.first, candidate.second, coarseStep, top, bottom, tplDescriptor)
                    ?: continue
                val best = pixel(screen, scaled, fine.first, fine.second, tplSum, tplSquare) ?: continue
                if (best.score < threshold) continue
                raw += Scored(best.left, best.top, best.right, best.bottom, best.score, scale)
            }
        }
        return suppress(raw, options.maxResults.coerceIn(1, 16))
    }

    // ---------------------------------------------------------------- 三个阶段

    /** 粗筛：8×8 描述子，在 [step] 网格上打分。返回 (x, y) 候选，按分数从高到低。 */
    private fun coarse(
        screen: GrayImage,
        integral: Integral,
        tw: Int,
        th: Int,
        top: Int,
        bottom: Int,
        step: Int,
        tpl: DoubleArray,
        gate: Double,
    ): List<Pair<Int, Int>> {
        val values = ArrayList<ScoredPoint>(24)
        val cells = DESCRIPTOR
        val scratch = DoubleArray(cells * cells)
        var y = top
        while (y + th <= bottom) {
            var x = 0
            while (x + tw <= screen.width) {
                fillDescriptor(scratch, integral, x, y, tw, th, cells)
                val score = correlate(scratch, tpl)
                if (score >= gate) values += ScoredPoint(x, y, score)
                x += step
            }
            y += step
        }
        if (values.size <= 8) return values.sortedByDescending { it.score }.map { it.x to it.y }
        return values.asSequence()
            .sortedByDescending { it.score }
            .take(8)
            .map { it.x to it.y }
            .toList()
    }

    /** 细化：在粗筛位置 ±[radius] 内逐像素找描述子最优的位置。 */
    private fun fine(
        screen: GrayImage,
        integral: Integral,
        tw: Int,
        th: Int,
        startX: Int,
        startY: Int,
        radius: Int,
        regionTop: Int,
        regionBottom: Int,
        tpl: DoubleArray,
    ): Pair<Int, Int>? {
        val cells = DESCRIPTOR
        val scratch = DoubleArray(cells * cells)
        var bestX = -1
        var bestY = -1
        var bestScore = Double.NEGATIVE_INFINITY
        val x0 = max(0, startX - radius)
        val x1 = min(screen.width - tw, startX + radius)
        val y0 = max(regionTop, startY - radius)
        val y1 = min(regionBottom - th, startY + radius)
        for (y in y0..y1) {
            for (x in x0..x1) {
                fillDescriptor(scratch, integral, x, y, tw, th, cells)
                val score = correlate(scratch, tpl)
                if (score > bestScore) {
                    bestScore = score
                    bestX = x
                    bestY = y
                }
            }
        }
        return if (bestX < 0) null else bestX to bestY
    }

    /** 定分：逐像素 ZNCC。只在最优位置 ±2 内找，代价可控，分数却比 8×8 描述子可靠。 */
    private fun pixel(
        screen: GrayImage,
        tpl: GrayImage,
        startX: Int,
        startY: Int,
        tplSum: Long,
        tplSquare: Long,
    ): Scored? {
        val radius = 2
        val n = tpl.width.toLong() * tpl.height
        var best: Scored? = null
        val x0 = max(0, startX - radius)
        val x1 = min(screen.width - tpl.width, startX + radius)
        val y0 = max(0, startY - radius)
        val y1 = min(screen.height - tpl.height, startY + radius)
        for (y in y0..y1) {
            for (x in x0..x1) {
                var sum = 0L
                var square = 0L
                var cross = 0L
                for (ty in 0 until tpl.height) {
                    val row = (y + ty) * screen.width + x
                    val trow = ty * tpl.width
                    for (tx in 0 until tpl.width) {
                        val v = screen.luma[row + tx].toInt() and 0xFF
                        sum += v
                        square += v.toLong() * v
                        cross += v.toLong() * (tpl.luma[trow + tx].toInt() and 0xFF)
                    }
                }
                val numerator = n * cross - sum * tplSum
                val left = n * square - sum * sum
                val right = n * tplSquare - tplSum * tplSum
                if (left <= 0 || right <= 0) continue
                val score = numerator / sqrt(left.toDouble() * right)
                if (best == null || score > best.score) {
                    best = Scored(x, y, x + tpl.width, y + tpl.height, score, 1.0)
                }
            }
        }
        return best
    }

    // ---------------------------------------------------------------- 描述子

    private fun descriptorOf(image: GrayImage, cells: Int): DoubleArray? {
        val values = DoubleArray(cells * cells)
        val cw = image.width.toDouble() / cells
        val ch = image.height.toDouble() / cells
        for (cy in 0 until cells) {
            val y0 = (cy * ch).toInt()
            val y1 = ((cy + 1) * ch).toInt().coerceAtMost(image.height)
            for (cx in 0 until cells) {
                val x0 = (cx * cw).toInt()
                val x1 = ((cx + 1) * cw).toInt().coerceAtMost(image.width)
                var sum = 0L
                var count = 0
                for (y in y0 until y1) {
                    val row = y * image.width
                    for (x in x0 until x1) {
                        sum += image.luma[row + x].toInt() and 0xFF
                        count++
                    }
                }
                values[cy * cells + cx] = if (count == 0) 0.0 else sum.toDouble() / count
            }
        }
        return normalize(values)
    }

    private fun fillDescriptor(
        out: DoubleArray,
        integral: Integral,
        x: Int,
        y: Int,
        tw: Int,
        th: Int,
        cells: Int,
    ) {
        for (cy in 0 until cells) {
            val t = y + cy * th / cells
            val b = y + (cy + 1) * th / cells
            for (cx in 0 until cells) {
                val l = x + cx * tw / cells
                val r = x + (cx + 1) * tw / cells
                val area = (r - l) * (b - t)
                out[cy * cells + cx] = if (area <= 0) 0.0 else integral.sum(l, t, r, b).toDouble() / area
            }
        }
        normalizeInPlace(out)
    }

    /** 相关系数；两边都已在 [fillDescriptor] / [descriptorOf] 里单位化。 */
    private fun correlate(values: DoubleArray, tpl: DoubleArray): Double {
        var dot = 0.0
        for (i in values.indices) dot += values[i] * tpl[i]
        return dot
    }

    private fun normalize(values: DoubleArray): DoubleArray? = values.also { normalizeInPlace(it) }
        .takeIf { it.any { v -> v != 0.0 } }

    private fun normalizeInPlace(values: DoubleArray) {
        var mean = 0.0
        for (v in values) mean += v
        mean /= values.size
        var square = 0.0
        for (i in values.indices) {
            values[i] -= mean
            square += values[i] * values[i]
        }
        if (square < 1e-6) {
            values.fill(0.0)
            return
        }
        val norm = sqrt(square)
        for (i in values.indices) values[i] /= norm
    }

    // ---------------------------------------------------------------- 工具

    private fun coarseStep(tw: Int, th: Int): Int = max(4, min(tw, th) / 6)

    private fun resample(src: GrayImage, width: Int, height: Int): GrayImage {
        if (width == src.width && height == src.height) return src
        val out = ByteArray(width * height)
        for (y in 0 until height) {
            val sy0 = y * src.height / height
            val sy1 = max(sy0 + 1, (y + 1) * src.height / height)
            for (x in 0 until width) {
                val sx0 = x * src.width / width
                val sx1 = max(sx0 + 1, (x + 1) * src.width / width)
                var sum = 0L
                var count = 0
                for (sy in sy0 until sy1) {
                    val row = sy * src.width
                    for (sx in sx0 until sx1) {
                        sum += src.luma[row + sx].toInt() and 0xFF
                        count++
                    }
                }
                out[y * width + x] = (sum / count.coerceAtLeast(1)).toByte()
            }
        }
        return GrayImage(width, height, out)
    }

    /** 跨尺度 NMS：同一条纹在 0.94 和 1.0 各命中一次，只能留分数高的那个。 */
    private fun suppress(hits: List<Scored>, maxResults: Int): List<TemplateHit> {
        if (hits.isEmpty()) return emptyList()
        val kept = ArrayList<Scored>(maxResults)
        for (hit in hits.sortedByDescending { it.score }) {
            if (kept.size >= maxResults) break
            if (kept.none { overlap(it, hit) }) kept += hit
        }
        return kept.map { TemplateHit(it.left, it.top, it.right, it.bottom, it.score, it.scale) }
    }

    private fun overlap(a: Scored, b: Scored): Boolean {
        val minSide = min(a.right - a.left, a.bottom - a.top).coerceAtLeast(4)
        val dx = (a.left + a.right) / 2 - (b.left + b.right) / 2
        val dy = (a.top + a.bottom) / 2 - (b.top + b.bottom) / 2
        if (dx * dx + dy * dy < (minSide / 2) * (minSide / 2)) return true
        val l = max(a.left, b.left)
        val t = max(a.top, b.top)
        val r = min(a.right, b.right)
        val btm = min(a.bottom, b.bottom)
        if (r <= l || btm <= t) return false
        val inter = (r - l).toLong() * (btm - t)
        val union = (a.right - a.left).toLong() * (a.bottom - a.top) +
            (b.right - b.left).toLong() * (b.bottom - b.top) - inter
        return union > 0 && inter.toDouble() / union >= 0.35
    }

    private fun GrayImage.sumLuma(): Long {
        var sum = 0L
        for (v in luma) sum += v.toInt() and 0xFF
        return sum
    }

    private fun GrayImage.sumSquare(): Long {
        var sum = 0L
        for (v in luma) {
            val x = (v.toInt() and 0xFF).toLong()
            sum += x * x
        }
        return sum
    }

    private class Scored(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val score: Double,
        val scale: Double,
    )

    private class ScoredPoint(val x: Int, val y: Int, val score: Double)

    /** 积分图：O(1) 求任意矩形和与平方和。 */
    private class Integral(image: GrayImage) {
        private val stride = image.width + 1
        private val sum = LongArray(stride * (image.height + 1))
        private val square = LongArray(stride * (image.height + 1))

        init {
            for (y in 0 until image.height) {
                var rowSum = 0L
                var rowSquare = 0L
                val base = (y + 1) * stride
                val prev = y * stride
                val imageRow = y * image.width
                for (x in 0 until image.width) {
                    val v = image.luma[imageRow + x].toInt() and 0xFF
                    rowSum += v
                    rowSquare += v.toLong() * v
                    sum[base + x + 1] = sum[prev + x + 1] + rowSum
                    square[base + x + 1] = square[prev + x + 1] + rowSquare
                }
            }
        }

        fun sum(left: Int, top: Int, right: Int, bottom: Int): Long =
            sum[bottom * stride + right] - sum[top * stride + right] -
                sum[bottom * stride + left] + sum[top * stride + left]

        fun square(left: Int, top: Int, right: Int, bottom: Int): Long =
            square[bottom * stride + right] - square[top * stride + right] -
                square[bottom * stride + left] + square[top * stride + left]
    }
}
