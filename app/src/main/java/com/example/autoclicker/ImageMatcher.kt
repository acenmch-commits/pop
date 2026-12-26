package com.example.autoclicker

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class ImageMatch(val x: Float, val y: Float, val score: Float)

object ImageMatcher {
    /** Pixel-template matching for a user-selected region, with coarse scan and local refinement. */
    fun findMatch(screen: Bitmap, template: Bitmap, minimumScore: Float = 0.88f): ImageMatch? {
        val tw = template.width
        val th = template.height
        val sw = screen.width
        val sh = screen.height
        if (tw < 8 || th < 8 || tw > sw || th > sh) return null

        val samples = 12
        val xs = IntArray(samples) { i -> ((i + 0.5f) * tw / samples).toInt().coerceIn(0, tw - 1) }
        val ys = IntArray(samples) { i -> ((i + 0.5f) * th / samples).toInt().coerceIn(0, th - 1) }
        val colors = IntArray(samples * samples)
        var index = 0
        for (y in ys) for (x in xs) colors[index++] = template.getPixel(x, y)

        val coarseStep = max(4, min(tw, th) / 3)
        var bestX = 0
        var bestY = 0
        var bestScore = -1f
        var y = 0
        while (y <= sh - th) {
            var x = 0
            while (x <= sw - tw) {
                val score = scoreAt(screen, x, y, xs, ys, colors)
                if (score > bestScore) {
                    bestScore = score
                    bestX = x
                    bestY = y
                }
                x += coarseStep
            }
            y += coarseStep
        }
        if (bestScore < minimumScore - 0.12f) return null

        val refineStep = max(1, coarseStep / 5)
        val fromX = max(0, bestX - coarseStep)
        val toX = min(sw - tw, bestX + coarseStep)
        val fromY = max(0, bestY - coarseStep)
        val toY = min(sh - th, bestY + coarseStep)
        y = fromY
        while (y <= toY) {
            var x = fromX
            while (x <= toX) {
                val score = scoreAt(screen, x, y, xs, ys, colors)
                if (score > bestScore) {
                    bestScore = score
                    bestX = x
                    bestY = y
                }
                x += refineStep
            }
            y += refineStep
        }
        return if (bestScore >= minimumScore) {
            ImageMatch(bestX + tw / 2f, bestY + th / 2f, bestScore)
        } else null
    }

    private fun scoreAt(
        screen: Bitmap,
        left: Int,
        top: Int,
        xs: IntArray,
        ys: IntArray,
        templateColors: IntArray
    ): Float {
        var totalDifference = 0L
        var count = 0
        var i = 0
        for (y in ys) {
            for (x in xs) {
                val a = templateColors[i++]
                val b = screen.getPixel(left + x, top + y)
                totalDifference += abs(((a shr 16) and 0xff) - ((b shr 16) and 0xff))
                totalDifference += abs(((a shr 8) and 0xff) - ((b shr 8) and 0xff))
                totalDifference += abs((a and 0xff) - (b and 0xff))
                count += 3
            }
        }
        return 1f - totalDifference.toFloat() / (count * 255f)
    }
}
