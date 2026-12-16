package com.didi.dimina.ext.objdetect

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith

/**
 * EfficientDet-Lite0 int8 + TFLite Task Library 接入回归（双模型回退经 ObjDetector
 * 抽象桥接）：
 * - bundled 模型（assets/efficientdet_lite0_int8.tflite）加载与推理管线不崩；
 * - labelCn/labelZh 双字段与 COCO 中文映射（??? 空槽 → 未知）；
 * - 无标签对象回退「物体/#id」不崩；
 * - bundled 回退分支（ML Kit 5 粗类）输出与 Task 路径同形。
 */
@RunWith(AndroidJUnit4::class)
class ObjDetectCustomModelTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    /** 白底合成图：允许 0 检出，detect 不抛错即视为推理管线可用。 */
    private fun whiteBitmap(): Bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.WHITE)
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

    /**
     * ⚠️ 模拟器双 APK instrumentation 环境有 Task Library native lib 加载已知限制
     * （教训：不要在模拟器跑 androidTest 全量），故 @Ignore 挡住模拟器；
     * 真机单 APK 无此问题——真机回归时临时摘牌跑单类：
     * ./gradlew :dimina:connectedDebugAndroidTest
     *   -Pandroid.testInstrumentationRunnerArguments.class=com.didi.dimina.ext.objdetect.ObjDetectCustomModelTest
     */
    @Ignore("模拟器双 APK native lib 限制；真机单 APK 无此问题，真机回归临时摘牌")
    @Test
    fun streamingDetectorLoadsAndProcesses() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        detectAndAssert(
            ObjDetectSession.buildDetector(context, streaming = true, classify = true),
            "streaming",
        )
    }

    @Ignore("模拟器双 APK native lib 限制；真机单 APK 无此问题，真机回归临时摘牌")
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
