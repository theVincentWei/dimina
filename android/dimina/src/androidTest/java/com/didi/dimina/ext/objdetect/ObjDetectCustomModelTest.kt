package com.didi.dimina.ext.objdetect

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith

/**
 * EfficientDet-Lite0 int8 + TFLite Task Library 接入回归（双模型回退经 ObjDetector
 * 抽象桥接）：
 * - bundled 模型（assets/efficientdet_lite0_int8.tflite）加载与推理管线不崩；
 * - 真实照片检出 COCO 细类（cup → 杯子），photo/attach 同一 detect 代码路径；
 * - labelCn/labelZh 双字段与 COCO 中文映射（??? 空槽 → 未知）；
 * - 无标签对象回退「物体/#id」不崩；
 * - bundled 回退分支（ML Kit 5 粗类）输出与 Task 路径同形。
 */
@RunWith(AndroidJUnit4::class)
class ObjDetectCustomModelTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    /**
     * 模拟器双 APK instrumentation 有 Task Library native lib 加载已知限制
     * （教训：不要在模拟器跑 androidTest 全量），检测器初始化类用例一律先
     * assume 真机——模拟器上显示 skipped 不算失败，真机自动全量运行。
     */
    private fun assumeRealDevice() {
        val f = android.os.Build.FINGERPRINT.lowercase()
        Assume.assumeTrue(
            "模拟器跳过（Task Library 双 APK native lib 限制）；真机无此问题",
            !f.contains("generic") && !f.contains("sdk_gphone") && !f.contains("emulator"),
        )
    }

    /** 白底合成图：允许 0 检出，detect 不抛错即视为推理管线可用。 */
    private fun whiteBitmap(): Bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.WHITE)
    }

    @Test
    fun streamingDetectorLoadsAndProcesses() {
        assumeRealDevice()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        detectAndAssert(
            ObjDetectSession.buildDetector(context, streaming = true, classify = true),
            "streaming",
        )
    }

    /** Task Library 初始化 + 同步推理管线（走 ObjDetector 统一接口）。 */
    private fun detectAndAssert(detector: ObjDetector, tag: String) {
        val bmp = whiteBitmap()
        val results = try {
            detector.detect(bmp)
        } catch (e: Exception) {
            throw AssertionError("$tag detect failed: ${e.message}", e)
        } finally {
            detector.close()
        }
        assertTrue("$tag result null", results != null)
    }

    @Test
    fun singleImageDetectorLoadsAndProcesses() {
        assumeRealDevice()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        detectAndAssert(
            ObjDetectSession.buildDetector(context, streaming = false, classify = true),
            "single",
        )
    }

    /**
     * 真实照片检出 COCO 细类回归：assets 真实杯子照片（Wikimedia Commons 实拍图，
     * 木桌白瓷杯占画面主体）→ Task Library 检出 cup 且中文映射「杯子」。
     * 与 photo/attach 走同一 [ObjDetector.detect] 代码路径，等效验证推理主路。
     */
    @Test
    fun realWorldPhotoDetectsCocoFineLabel() {
        assumeRealDevice()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = instrumentation.context.assets.open("objdetect-cup.jpg").use {
            BitmapFactory.decodeStream(it)
        }
        assertTrue("test asset decode failed", bitmap.width > 0)
        val detector = ObjDetectSession.buildDetector(context, streaming = false, classify = true)
        val results = try {
            detector.detect(bitmap)
        } finally {
            detector.close()
        }
        // 逐检出打日志（logcat/instrumentation stdout 直接核对细标签与中文映射）。
        for (r in results) {
            android.util.Log.i(
                "ObjDetectCustomModelTest",
                "detect: label=${r.label} score=${r.score} box=[${r.box.left.toInt()},${r.box.top.toInt()},${r.box.right.toInt()},${r.box.bottom.toInt()}] zh=${ObjDetectSession.zhLabelOf(r.label)}",
            )
        }
        assertTrue("expected detections on real cup photo, got ${results.size}", results.isNotEmpty())
        val cup = results.firstOrNull { it.label == "cup" }
        assertTrue(
            "expected label=cup among ${results.map { it.label }}",
            cup != null,
        )
        assertEquals("杯子", ObjDetectSession.zhLabelOf(checkNotNull(cup).label))
    }

    @Test
    fun noCategoryFallsBackWithoutCrash() {
        // 无标签对象回退「物体#id」（bundled 回退分支带 trackingId）。
        val obj = ObjDetectResult(RectF(10f, 20f, 300f, 400f), label = "", score = 1f, trackingId = 5)
        val json = ObjDetectSession.detectedObjectJson(obj, ordinal = 1, box = null)
        assertEquals("object", json.optString("label"))
        assertEquals("物体#5", json.optString("labelZh"))
        assertEquals("物体#5", json.optString("labelCn"))
        assertEquals(5, json.optInt("id"))
        assertTrue(json.has("score"))
        assertEquals(4, json.optJSONArray("box")!!.length())
    }

    @Test
    fun noCategoryWithoutTrackingIdUsesOrdinal() {
        // Task 路径无 trackingId：id 降级为帧内序号、标签兜底「物体」。
        val obj = ObjDetectResult(RectF(0f, 0f, 10f, 10f), label = "", score = 1f, trackingId = null)
        val json = ObjDetectSession.detectedObjectJson(obj, ordinal = 3, box = null)
        assertEquals("object", json.optString("label"))
        assertEquals("物体", json.optString("labelZh"))
        assertEquals("物体", json.optString("labelCn"))
        assertEquals(3, json.optInt("id"))
    }

    @Test
    fun labelCnMapsCocoChineseAndUnknownSlots() {
        val samples = listOf(
            Triple("cup", "杯子", 1),
            Triple("chair", "椅子", 2),
            Triple("cell phone", "手机", 3),
        )
        for ((en, cn, id) in samples) {
            val obj = ObjDetectResult(RectF(0f, 0f, 100f, 100f), label = en, score = 0.9f, trackingId = null)
            val json = ObjDetectSession.detectedObjectJson(obj, ordinal = 1, box = null)
            assertEquals(en, json.optString("label"))
            assertEquals(cn, json.optString("labelZh"))
            assertEquals(cn, json.optString("labelCn"))
        }
        // 模型空槽位 → 未知
        val unknown = ObjDetectResult(RectF(0f, 0f, 10f, 10f), label = "???", score = 0.9f, trackingId = null)
        val json3 = ObjDetectSession.detectedObjectJson(unknown, ordinal = 1, box = null)
        assertEquals("未知", json3.optString("labelZh"))
        assertEquals("未知", json3.optString("labelCn"))
        // 未命中查表回退英文
        val alien = ObjDetectResult(RectF(0f, 0f, 10f, 10f), label = "nonexistent", score = 0.9f, trackingId = null)
        val json4 = ObjDetectSession.detectedObjectJson(alien, ordinal = 1, box = null)
        assertEquals("nonexistent", json4.optString("labelZh"))
        assertEquals("nonexistent", json4.optString("labelCn"))
    }

    @Test
    fun detectionsJsonShapeForMiniProgram() {
        val obj = ObjDetectResult(RectF(93f, 644f, 1366f, 1820f), label = "cup", score = 0.86f, trackingId = null)
        val json = JSONObject(ObjDetectSession.detectionsJson(listOf(obj), 10).getJSONObject(0).toString())
        assertEquals(1, json.optInt("id"))
        assertEquals("cup", json.optString("label"))
        assertEquals("杯子", json.optString("labelZh"))
        assertEquals("杯子", json.optString("labelCn"))
        assertEquals(0.86, json.optDouble("score"), 1e-6)
        assertEquals(4, json.optJSONArray("box")!!.length())
        // box 保持检测帧像素系（photo/定格照契约）。
        assertEquals(93.0, json.optJSONArray("box")!!.getDouble(0), 1e-6)
    }

    @Test
    fun zhLabelApiShape() {
        // zhLabelOf 已切 String 签名（两套 API 共用），核心映射抽样回归。
        assertEquals("杯子", ObjDetectSession.zhLabelOf("cup"))
        assertEquals("未知", ObjDetectSession.zhLabelOf("???"))
        assertEquals("", ObjDetectSession.zhLabelOf("  "))
        assertEquals("alien", ObjDetectSession.zhLabelOf("alien"))
    }
}
