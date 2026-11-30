package com.patterndetect

import kotlin.math.max
import kotlin.math.min

/**
 * Finds a short laser flash in a stream of YUV frames from a camera that does not move.
 *
 * Per frame:
 *  1. Compare luma (Y) with a slowly adapting background model.
 *  2. Pixels much brighter than their background are candidates.
 *  3. Candidates are grouped into 8-connected blobs, filtered by size.
 *  4. A blob must also be redder than its background (V / Cr channel), checked around the blob,
 *     because a strong red laser often saturates to a white core with a red ring.
 *  5. The strongest surviving blob's brightness-weighted centroid is the hit.
 *
 * Background adapts quickly for normal pixels and very slowly for candidate pixels, so a
 * brief flash doesn't get learned, but a changed surface or lighting is absorbed in seconds.
 *
 * Not thread-safe: call [process] from one thread only. The tunables are read every frame.
 */
class LaserDetector(val width: Int, val height: Int) {

    /** Position is normalized to 0..1 in image coordinates. */
    class Blob(val x: Float, val y: Float, val area: Int, val peak: Int, val rise: Int, val redness: Int)

    @Volatile var diffThreshold = 40   // min brightness rise over background (0..255)
    @Volatile var redThreshold = 25    // min Cr rise over background (real laser hit measured ~95)
    @Volatile var requireRed = true

    var minArea = 3   // real dot is ~80 px; rejects single noisy pixels
    var maxArea = max(50, width * height / 1500)

    /** Background learning rate for normal pixels (~1 s time constant at 30 fps). */
    var alpha = 0.03f
    /** Learning rate for pixels that currently look like a hit. */
    var alphaSlow = 0.004f

    var lastMaxDiff = 0
        private set
    var lastCandidates = 0
        private set

    private val n = width * height
    private val cw = width / 2
    private val ch = height / 2
    private val bgY = FloatArray(n)
    private val bgV = FloatArray(cw * ch)
    private val mask = ByteArray(n)        // 0 = none, 1 = candidate, 2 = visited
    private val maxCandidates = n / 50     // more than 2% changed => global change, not a laser
    private val cand = IntArray(maxCandidates)
    private val stack = IntArray(maxCandidates)

    private var initialized = false
    private var warmup = 0

    fun reset() {
        initialized = false
    }

    fun process(
        y: ByteArray, yStride: Int,
        v: ByteArray, vStride: Int, vPixStride: Int,
        detect: Boolean,
    ): Blob? {
        if (!initialized) {
            initBackground(y, yStride, v, vStride, vPixStride)
            initialized = true
            warmup = WARMUP_FRAMES
            return null
        }

        val thr = diffThreshold
        val a = alpha
        var count = 0
        var maxD = 0

        for (row in 0 until height) {
            val rowOff = row * yStride
            val base = row * width
            for (col in 0 until width) {
                val i = base + col
                val cur = y[rowOff + col].toInt() and 0xFF
                val b = bgY[i]
                val d = cur - b.toInt()
                if (d > maxD) maxD = d
                if (d > thr) {
                    if (count < maxCandidates) {
                        cand[count] = i
                        mask[i] = 1
                    }
                    count++
                } else {
                    bgY[i] = b + (cur - b) * a
                }
            }
        }
        lastMaxDiff = maxD
        lastCandidates = count

        if (count > maxCandidates) {
            // Light switched on, something moved through the view, etc. Relearn the scene.
            mask.fill(0)
            initBackground(y, yStride, v, vStride, vPixStride)
            warmup = WARMUP_FRAMES
            return null
        }

        val result = if (detect && warmup == 0 && count > 0) {
            findBest(count, y, yStride, v, vStride, vPixStride)
        } else null

        // During warmup absorb candidates at the normal rate (they're mostly noise then).
        val slow = if (warmup > 0) a else alphaSlow
        for (k in 0 until count) {
            val i = cand[k]
            val cur = y[(i / width) * yStride + i % width].toInt() and 0xFF
            bgY[i] += (cur - bgY[i]) * slow
            mask[i] = 0
        }

        updateChroma(v, vStride, vPixStride)
        if (warmup > 0) warmup--
        return result
    }

    private fun findBest(
        count: Int,
        y: ByteArray, yStride: Int,
        v: ByteArray, vStride: Int, vPixStride: Int,
    ): Blob? {
        var best: Blob? = null
        var bestScore = 0f

        for (k in 0 until count) {
            val seed = cand[k]
            if (mask[seed].toInt() != 1) continue

            var sp = 0
            stack[sp++] = seed
            mask[seed] = 2
            var area = 0
            var sw = 0f
            var sx = 0f
            var sy = 0f
            var peak = 0
            var rise = 0
            var minX = width
            var maxX = -1
            var minY = height
            var maxY = -1

            while (sp > 0) {
                val i = stack[--sp]
                val px = i % width
                val py = i / width
                val cur = y[py * yStride + px].toInt() and 0xFF
                val w = max(1f, cur - bgY[i])
                area++
                sw += w
                sx += w * (px + 0.5f)
                sy += w * (py + 0.5f)
                if (cur > peak) peak = cur
                val r = cur - bgY[i].toInt()
                if (r > rise) rise = r
                if (px < minX) minX = px
                if (px > maxX) maxX = px
                if (py < minY) minY = py
                if (py > maxY) maxY = py

                for (dy in -1..1) {
                    val ny = py + dy
                    if (ny < 0 || ny >= height) continue
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = px + dx
                        if (nx < 0 || nx >= width) continue
                        val j = ny * width + nx
                        if (mask[j].toInt() == 1) {
                            mask[j] = 2
                            stack[sp++] = j
                        }
                    }
                }
            }

            if (area < minArea || area > maxArea) continue
            val red = maxRedness(minX - 3, minY - 3, maxX + 3, maxY + 3, v, vStride, vPixStride)
            if (requireRed && red < redThreshold) continue

            if (sw > bestScore) {
                bestScore = sw
                best = Blob(sx / sw / width, sy / sw / height, area, peak, rise, red)
            }
        }
        return best
    }

    /** Max rise of Cr over background inside a luma-space box (clamped). */
    private fun maxRedness(x0: Int, y0: Int, x1: Int, y1: Int, v: ByteArray, vStride: Int, vPix: Int): Int {
        val cx0 = max(0, x0 / 2)
        val cy0 = max(0, y0 / 2)
        val cx1 = min(cw - 1, x1 / 2)
        val cy1 = min(ch - 1, y1 / 2)
        var best = Int.MIN_VALUE
        for (cy in cy0..cy1) {
            for (cx in cx0..cx1) {
                val cur = v[cy * vStride + cx * vPix].toInt() and 0xFF
                val d = cur - bgV[cy * cw + cx].toInt()
                if (d > best) best = d
            }
        }
        return best
    }

    private fun updateChroma(v: ByteArray, vStride: Int, vPix: Int) {
        val a = alpha
        for (cy in 0 until ch) {
            val rowOff = cy * vStride
            val base = cy * cw
            for (cx in 0 until cw) {
                val cur = v[rowOff + cx * vPix].toInt() and 0xFF
                val i = base + cx
                bgV[i] += (cur - bgV[i]) * a
            }
        }
    }

    private fun initBackground(y: ByteArray, yStride: Int, v: ByteArray, vStride: Int, vPix: Int) {
        for (row in 0 until height) {
            val rowOff = row * yStride
            val base = row * width
            for (col in 0 until width) bgY[base + col] = (y[rowOff + col].toInt() and 0xFF).toFloat()
        }
        for (cy in 0 until ch) {
            val rowOff = cy * vStride
            val base = cy * cw
            for (cx in 0 until cw) bgV[base + cx] = (v[rowOff + cx * vPix].toInt() and 0xFF).toFloat()
        }
    }

    companion object {
        const val WARMUP_FRAMES = 10
    }
}
