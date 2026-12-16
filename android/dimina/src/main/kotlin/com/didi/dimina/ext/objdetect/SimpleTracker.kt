package com.didi.dimina.ext.objdetect

import android.graphics.RectF

/**
 * 帧间 IoU 跟踪器：Task Library 无内置 tracking（ML Kit STREAM_MODE 特性），
 * 用 IoU 匹配补齐 trackId 连续性。同一检测器链路独占一个实例（live 页与
 * attach 会话各自实例化，互不串流）。
 *
 * 规则：帧间 box IoU > 0.4 视为同一目标延续 id；新目标分配递增 id；连续
 * [MAX_MISSES] 帧未匹配删除；页面重开/attach 重挂调用 [reset]。
 */
internal class SimpleTracker(
    private val iouThreshold: Double = 0.4,
    private val maxMisses: Int = 3,
) {
    private data class Track(val id: Int, var box: RectF, var misses: Int)

    private var nextId = 1
    private val tracks = mutableListOf<Track>()

    /** 对一帧的所有 box 分配 trackId（顺序与入参一致）。 */
    fun assignAll(boxes: List<RectF>, frameWidth: Int, frameHeight: Int): List<Int> {
        // 归一化 box：不同分辨率档位（比例切换/分辨率变更）下 IoU 尺度一致。
        val fw = frameWidth.coerceAtLeast(1).toFloat()
        val fh = frameHeight.coerceAtLeast(1).toFloat()
        val normalized = boxes.map {
            RectF(it.left / fw, it.top / fh, it.right / fw, it.bottom / fh)
        }

        val result = IntArray(normalized.size)
        val unmatchedTracks = tracks.toMutableList()
        for ((index, box) in normalized.withIndex()) {
            val best = unmatchedTracks.maxByOrNull { iou(it.box, box) }
            if (best != null && iou(best.box, box) > iouThreshold) {
                best.box = box
                best.misses = 0
                result[index] = best.id
                unmatchedTracks.remove(best)
            } else {
                val id = nextId++
                tracks.add(Track(id, box, 0))
                result[index] = id
            }
        }

        for (track in unmatchedTracks) {
            track.misses++
        }
        tracks.removeAll { it.misses > maxMisses }
        return result.toList()
    }

    fun reset() {
        tracks.clear()
    }

    private fun iou(a: RectF, b: RectF): Double {
        val left = maxOf(a.left, b.left)
        val top = maxOf(a.top, b.top)
        val right = minOf(a.right, b.right)
        val bottom = minOf(a.bottom, b.bottom)
        val intersectionW = (right - left).coerceAtLeast(0f)
        val intersectionH = (bottom - top).coerceAtLeast(0f)
        val intersection = (intersectionW * intersectionH).toDouble()
        val areaA = ((a.right - a.left) * (a.bottom - a.top)).toDouble()
        val areaB = ((b.right - b.left) * (b.bottom - b.top)).toDouble()
        val union = areaA + areaB - intersection
        return if (union > 0) intersection / union else 0.0
    }
}
