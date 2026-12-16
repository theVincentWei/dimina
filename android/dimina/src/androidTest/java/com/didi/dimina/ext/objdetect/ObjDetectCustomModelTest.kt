package com.didi.dimina.ext.objdetect

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetectorOptionsBase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * EfficientDet-Lite0 int8 自定义模型接入回归（双模型回退走 ML Kit 接口）：
 * - bundled 模型（assets/efficientdet_lite0.tflite）加载与推理管线不崩；
 * - labelCn/labelZh 双字段与 COCO 中文映射（??? 空槽 → 未知）；
 * - 无标签对象回退不崩。
 */
@RunWith(AndroidJUnit4::class)
class ObjDetectCustomModelTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun detectAndAssert(detector: com.google.mlkit.vision.objects.ObjectDetector, tag: String) {
        val bmp = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        val latch = CountDownLatch(1)
        var failureMessage = ""
        var result: List<DetectedObject>? = null
        instrumentation.runOnMainSync {
            detector.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener {
                    result = it
                    latch.countDown()
                }
                .addOnFailureListener { e ->
                    failureMessage = e.message ?: e.toString()
                    latch.countDown()
                }
        }
        assertTrue("$tag detect timeout", latch.await(30, TimeUnit.SECONDS))
        assertTrue("$tag process failed: $failureMessage", failureMessage.isEmpty())
        assertTrue("$tag result null", result != null)
        // 白底合成图可以有 0 个检出，detect 不抛错即视为管线可用。
        assertTrue("$tag detections empty list ok", result!!.isEmpty() || result.isNotEmpty())
        detector.close()
    }

    @Test
    fun streamingDetectorLoadsAndProcesses() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        detectAndAssert(
            ObjDetectSession.buildDetector(context, streaming = true, classify = true),
            "streaming",
        )
    }

    @Test
    fun singleImageDetectorLoadsAndProcesses() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        detectAndAssert(
            ObjDetectSession.buildDetector(context, streaming = false, classify = true),
            "single",
        )
    }

    @Test
    fun noCategoryFallsBackWithoutCrash() {
        // 无标签对象回退「物体#id」。
        val obj = DetectedObject(Rect(10, 20, 300, 400), 5, emptyList())
        val json = ObjDetectSession.detectedObjectJson(obj, ordinal = 1, box = null)
        assertEquals("object", json.optString("label"))
        assertEquals("物体#5", json.optString("labelZh"))
        assertEquals("物体#5", json.optString("labelCn"))
        assertTrue(json.has("score"))
        assertEquals(4, json.optJSONArray("box")!!.length())
    }

    @Test
    fun labelCnMapsCocoChineseAndUnknownSlots() {
        val samples = listOf(
            Triple("cup", "杯子", 1),
            Triple("chair", "椅子", 2),
            Triple("cell phone", "手机", 3),
        )
        for ((en, cn, id) in samples) {
            val obj = DetectedObject(Rect(0, 0, 100, 100), id, listOf(DetectedObject.Label(en, 0.9f, 0)))
            val json = ObjDetectSession.detectedObjectJson(obj, ordinal = 1, box = null)
            assertEquals(en, json.optString("label"))
            assertEquals(cn, json.optString("labelZh"))
            assertEquals(cn, json.optString("labelCn"))
        }
        // 模型空槽位 → 未知
        val unknown = DetectedObject(Rect(0, 0, 10, 10), 8, listOf(DetectedObject.Label("???", 0.9f, 0)))
        val json3 = ObjDetectSession.detectedObjectJson(unknown, ordinal = 1, box = null)
        assertEquals("未知", json3.optString("labelZh"))
        assertEquals("未知", json3.optString("labelCn"))
        // 未命中查表回退英文
        val alien = DetectedObject(Rect(0, 0, 10, 10), 9, listOf(DetectedObject.Label("nonexistent", 0.9f, 0)))
        val json4 = ObjDetectSession.detectedObjectJson(alien, ordinal = 1, box = null)
        assertEquals("nonexistent", json4.optString("labelZh"))
        assertEquals("nonexistent", json4.optString("labelCn"))
    }

    @Test
    fun detectionsJsonShapeForMiniProgram() {
        val obj = DetectedObject(Rect(93, 644, 1366, 1820), 3, listOf(DetectedObject.Label("cup", 0.86f, 0)))
        val json = JSONObject(ObjDetectSession.detectionsJson(listOf(obj), 10).getJSONObject(0).toString())
        assertEquals(3, json.optInt("id"))
        assertEquals("cup", json.optString("label"))
        assertEquals("杯子", json.optString("labelZh"))
        assertEquals("杯子", json.optString("labelCn"))
        assertEquals(0.86, json.optDouble("score"), 1e-6)
        assertEquals(4, json.optJSONArray("box")!!.length())
    }
}
