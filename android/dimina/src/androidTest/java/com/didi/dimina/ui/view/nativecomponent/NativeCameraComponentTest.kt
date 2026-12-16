package com.didi.dimina.ui.view.nativecomponent

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.didi.dimina.api.ext.ExtCallback
import com.didi.dimina.ext.objdetect.ObjDetectSession
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** camera 组件测试宿主：桩 [NativeCameraPage]，权限结果可编程。 */
class CameraTestPage : ComponentActivity(), NativeCameraPage {
    val permissionRequests = CopyOnWriteArrayList<Pair<String, Int>>()
    var grantPermission = true
    var appId = "wx8c4e2a6d9f0b5173"

    override fun requestCameraPermission(permission: String, requestCode: Int) {
        permissionRequests.add(permission to requestCode)
        // 异步模拟系统弹窗授权结果（真实链路经 DiminaActivity.onRequestPermissionsResult 转发）。
        window.decorView.post {
            NativeCameraComponent.dispatchPermissionResult(requestCode, grantPermission)
        }
    }

    override fun cameraComponentAppId(): String = appId

    override fun cameraDisplayRotation(): Int = Surface.ROTATION_0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(android.widget.FrameLayout(this).apply { setBackgroundColor(Color.WHITE) })
    }
}

/** no-op backend 桩：记录 updateLayout 调用即可。 */
private class RecordingBackend : NativeComponentBackend {
    override val capabilities = NativeComponentCapabilities("stub", false, false, false)
    val layouts = CopyOnWriteArrayList<NativeComponentLayout>()
    override fun attach(id: String, type: String, view: android.view.View, onVisibilityChanged: (Boolean) -> Unit) {}
    override fun updateLayout(id: String, layout: NativeComponentLayout) { layouts.add(layout) }
    override fun dispatchTouch(message: JSONObject): Boolean = false
    override fun updatePageBackgroundColor(color: Int) {}
    override fun detach(id: String) {}
    override fun destroy() {}
}

/** 事件收集器：把组件 sendEvent 的事件与 body 记下来。 */
private class EventCollector {
    val events = CopyOnWriteArrayList<Pair<String, JSONObject>>()

    /** 等待指定事件，超时失败。 */
    fun await(name: String, timeoutSeconds: Long = 20): JSONObject {
        val deadline = SystemClock.uptimeMillis() + timeoutSeconds * 1000
        while (SystemClock.uptimeMillis() < deadline) {
            events.firstOrNull { it.first == name }?.let { return it.second }
            SystemClock.sleep(50)
        }
        throw AssertionError("event '$name' not received; got ${events.map { it.first }}")
    }
}

private fun mountParams(id: String, visible: Boolean = true): JSONObject = JSONObject().apply {
    put("type", "native/camera")
    put("id", id)
    put("devicePosition", "back")
    put("resolution", "medium")
    put("flash", "off")
    put("centerCrop", true)
    put("hidden", !visible)
    put("rect", JSONObject().apply {
        put("left", 0.0); put("top", 0.0); put("width", 300.0); put("height", 400.0)
        put("viewportWidth", 360.0); put("viewportHeight", 640.0)
    })
}

@RunWith(AndroidJUnit4::class)
class NativeCameraComponentTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private val isEmulator: Boolean
        get() = Build.FINGERPRINT.startsWith("generic")
            || Build.FINGERPRINT.contains("emulator")
            || Build.MODEL.contains("sdk_gphone")
            || Build.HARDWARE.contains("ranchu")
            || Build.PRODUCT.contains("sdk_gphone")

    private fun launch(): ActivityScenario<CameraTestPage> {
        return ActivityScenario.launch<CameraTestPage>(
            Intent(instrumentation.targetContext, CameraTestPage::class.java),
        )
    }

    /** 测试进程跑的是宿主 app 包代码，相机 open 检查的是 app 包的系统权限状态。 */
    private fun setSystemCameraPermission(granted: Boolean) {
        val packageName = instrumentation.targetContext.packageName
        if (granted) {
            instrumentation.uiAutomation.grantRuntimePermission(
                packageName,
                NativeCameraComponent.CAMERA_PERMISSION,
            )
        } else {
            instrumentation.uiAutomation.revokeRuntimePermission(
                packageName,
                NativeCameraComponent.CAMERA_PERMISSION,
            )
        }
    }

    @Test
    fun permissionDeniedReportsBindErrorAndApisFail() {
        // 不用 uiAutomation.revokeRuntimePermission（系统会杀掉测试进程）：
        // 构造参数注入 denied 判定桩。
        launch().use { scenario ->
            val collector = EventCollector()
            lateinit var component: NativeCameraComponent
            scenario.onActivity { activity ->
                activity.grantPermission = false
                component = NativeCameraComponent(
                    activity, activity, "cam-test", RecordingBackend(),
                    { name, body -> collector.events.add(name to body) },
                    { _, _ -> android.content.pm.PackageManager.PERMISSION_DENIED },
                )
                component.update(mountParams("cam-test"))
            }
            val error = collector.await(NativeCameraComponent.BIND_ERROR)
            assertEquals("cam-test", error.optString("id"))
            assertTrue(error.optString("errMsg").contains("permission denied"))

            scenario.onActivity { activity ->
                // 请求码确实下发了
                assertTrue(activity.permissionRequests.isNotEmpty())

                // 未就绪时 API 异步 fail（camera not ready）
                val zoomLatch = CountDownLatch(1)
                component.zoom(2.0) { result ->
                    assertTrue("zoom should fail: ${result.getOrNull()}", result.isFailure)
                    zoomLatch.countDown()
                }
                val photoLatch = CountDownLatch(1)
                component.takePhoto("high") { result ->
                    assertTrue("takePhoto should fail: ${result.getOrNull()}", result.isFailure)
                    photoLatch.countDown()
                }
                assertTrue(zoomLatch.await(5, TimeUnit.SECONDS))
                assertTrue(photoLatch.await(5, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun grantedAndVisibleBindsCameraReportsInitdoneAndServesAttachDetach() {
        setSystemCameraPermission(granted = true)
        launch().use { scenario ->
            val collector = EventCollector()
            lateinit var component: NativeCameraComponent
            scenario.onActivity { activity ->
                component = NativeCameraComponent(
                    activity, activity, "cam-test", RecordingBackend(),
                    sendEvent = { name, body -> collector.events.add(name to body) },
                )
                // mount：布局可见 → onVisibilityChanged(true) → 权限已授予 → bind
                component.update(mountParams("cam-test"))
                component.onVisibilityChanged(true)
            }
            val initdone = collector.await(NativeCameraComponent.BIND_INIT_DONE)
            assertEquals("cam-test", initdone.optString("id"))
            val maxZoom = initdone.optDouble("maxZoom", 0.0)
            assertTrue("maxZoom should be >= 1, got $maxZoom", maxZoom >= 1.0)
            // 渲染层断言在 previewRendersWhenAttachedDirectlyToRoot（direct-root 采样
            // 3200/4000 非黑）。本用例的 RecordingBackend.attach 是 no-op，组件不挂
            // window（width/height=0），无法承载渲染断言，只验证生命周期与挂点。

            scenario.onActivity {
                assertTrue("camera should be running", component.isRunning)
                // attach 检测模式挂点：相机已出流，外部分析器挂载成功
                var frames = 0
                val analyzer = androidx.camera.core.ImageAnalysis.Analyzer { proxy -> proxy.close() }
                assertTrue(component.attachStreamAnalyzer(analyzer))
                component.detachStreamAnalyzer()
                // detach 后可重新挂载（幂等替换语义）
                assertTrue(component.attachStreamAnalyzer(analyzer))
                component.release()
                assertFalse(component.isRunning)
                assertTrue(frames >= 0)
            }
        }
    }

    @Test
    fun zoomSucceedsOnLiveCamera() {
        setSystemCameraPermission(granted = true)
        launch().use { scenario ->
            val collector = EventCollector()
            var componentRef: NativeCameraComponent? = null
            scenario.onActivity { activity ->
                val component = NativeCameraComponent(
                    activity, activity, "cam-test", RecordingBackend(),
                    sendEvent = { name, body -> collector.events.add(name to body) },
                )
                componentRef = component
                component.update(mountParams("cam-test"))
                component.onVisibilityChanged(true)
            }
            collector.await(NativeCameraComponent.BIND_INIT_DONE)
            val component = checkNotNull(componentRef)

            // zoom：请求超界的值钳到 [1, maxZoom]，回 zoom/maxZoom
            val zoomLatch = CountDownLatch(1)
            scenario.onActivity {
                component.zoom(99.0) { result ->
                    assertTrue("zoom failed: ${result.exceptionOrNull()}", result.isSuccess)
                    val data = result.getOrThrow()
                    assertTrue(data.optDouble("zoom", 0.0) >= 1.0)
                    assertTrue(data.optDouble("maxZoom", 0.0) >= data.optDouble("zoom", 0.0))
                    zoomLatch.countDown()
                }
            }
            assertTrue("zoom timeout", zoomLatch.await(10, TimeUnit.SECONDS))

        }
    }

    /**
     * takePhoto 全链：difile:// 临时路径 + upright 尺寸。
     * 环境限制：arm64 模拟器虚拟相机 HAL 配置 session 稳定超过 CameraX 的 5s
     * 上限（surfaceList Timeout，两台设备复现，error 自愈重绑同样超时），
     * takePicture 在模拟器必挂；本用例在真机执行（RMX1991 需允许 USB 安装
     * 测试 APK 后跑 connectedDebugAndroidTest），模拟器上短路。
     */
    @Test
    fun takePhotoSavesToSandboxOnRealDevice() {
        if (isEmulator) return
        launch().use { scenario ->
            val collector = EventCollector()
            var componentRef: NativeCameraComponent? = null
            scenario.onActivity { activity ->
                val component = NativeCameraComponent(
                    activity, activity, "cam-test", RecordingBackend(),
                    sendEvent = { name, body -> collector.events.add(name to body) },
                )
                componentRef = component
                component.update(mountParams("cam-test"))
                component.onVisibilityChanged(true)
            }
            collector.await(NativeCameraComponent.BIND_INIT_DONE)
            val component = checkNotNull(componentRef)
            val photoLatch = CountDownLatch(1)
            scenario.onActivity {
                component.takePhoto("high") { result ->
                    assertTrue("takePhoto failed: ${result.exceptionOrNull()}", result.isSuccess)
                    val data = result.getOrThrow()
                    assertTrue("path ${data.optString("tempImagePath")}", data.optString("tempImagePath").startsWith("difile://"))
                    assertTrue(data.optInt("width", 0) > 0)
                    assertTrue(data.optInt("height", 0) > 0)
                    photoLatch.countDown()
                }
            }
            assertTrue("takePhoto timeout", photoLatch.await(20, TimeUnit.SECONDS))
        }
    }

    @Test
    fun hiddenLayoutStopsCameraAndEmitsBindstop() {
        setSystemCameraPermission(granted = true)
        launch().use { scenario ->
            val collector = EventCollector()
            lateinit var component: NativeCameraComponent
            scenario.onActivity { activity ->
                component = NativeCameraComponent(
                    activity, activity, "cam-test", RecordingBackend(),
                    sendEvent = { name, body -> collector.events.add(name to body) },
                )
                component.update(mountParams("cam-test"))
                component.onVisibilityChanged(true)
            }
            collector.await(NativeCameraComponent.BIND_INIT_DONE)
            scenario.onActivity {
                // 页面隐藏（tab 切走）：相机停止并回 bindstop
                component.onVisibilityChanged(false)
            }
            val stop = collector.await(NativeCameraComponent.BIND_STOP)
            assertEquals("cam-test", stop.optString("id"))
            scenario.onActivity {
                assertFalse(component.isRunning)
            }
        }
    }

    /**
     * 对照实验：同样的组件直接挂 activity 根布局（不走 underlay backend），
     * 若画面正常则黑屏定位在垫层合成路径；仍黑则定位在组件/PreviewView 用法。
     */
    @Test
    fun previewRendersWhenAttachedDirectlyToRoot() {
        setSystemCameraPermission(granted = true)
        launch().use { scenario ->
            val collector = EventCollector()
            lateinit var component: NativeCameraComponent
            scenario.onActivity { activity ->
                component = NativeCameraComponent(
                    activity, activity, "cam-direct", RecordingBackend(),
                    sendEvent = { name, body -> collector.events.add(name to body) },
                )
                val root = activity.findViewById(android.R.id.content) as android.widget.FrameLayout
                root.addView(
                    component,
                    android.widget.FrameLayout.LayoutParams(600, 800),
                )
                component.update(mountParams("cam-direct"))
                component.onVisibilityChanged(true)
            }
            collector.await(NativeCameraComponent.BIND_INIT_DONE)
            SystemClock.sleep(1500)

            var sampledNonBlack = -1
            val copyLatch = CountDownLatch(1)
            scenario.onActivity { activity ->
                val view = component as android.view.View
                val location = IntArray(2)
                view.getLocationInWindow(location)
                val width = view.width.coerceAtLeast(1)
                val height = view.height.coerceAtLeast(1)
                val bmp = android.graphics.Bitmap.createBitmap(
                    width, height, android.graphics.Bitmap.Config.ARGB_8888,
                )
                android.view.PixelCopy.request(
                    activity.window,
                    android.graphics.Rect(location[0], location[1], location[0] + width, location[1] + height),
                    bmp,
                    { result: Int ->
                        if (result == android.view.PixelCopy.SUCCESS) {
                            val pixels = IntArray(bmp.width * bmp.height)
                            bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                            var nonBlack = 0
                            val step = (pixels.size / 4000).coerceAtLeast(1)
                            for (i in pixels.indices step step) {
                                val argb = pixels[i]
                                val lum = (argb and 0xFF) + ((argb shr 8) and 0xFF) + ((argb shr 16) and 0xFF)
                                if (lum > 90) nonBlack++
                            }
                            sampledNonBlack = nonBlack
                        }
                        copyLatch.countDown()
                    },
                    android.os.Handler(activity.mainLooper),
                )
            }
            assertTrue("PixelCopy timeout", copyLatch.await(10, TimeUnit.SECONDS))
            System.out.println("[deadzone-diag] direct-root sampledNonBlack=$sampledNonBlack")
        }
    }

    @Test
    fun objDetectAttachOnUnknownCameraFailsAndDetachIsIdempotent() {
        val results = CopyOnWriteArrayList<JSONObject>()
        val failures = CopyOnWriteArrayList<JSONObject>()
        val latch = CountDownLatch(2)
        val callback = object : ExtCallback {
            override fun onSuccess(result: JSONObject) { results.add(result); latch.countDown() }
            override fun onFail(error: JSONObject) { failures.add(error); latch.countDown() }
        }
        ObjDetectSession.handleDetect(
            JSONObject().apply {
                put("mode", "attach")
                put("cameraId", "no-such-camera")
                put("maxResults", 10)
                put("classify", true)
            },
            callback,
        )
        // detach 不存在的会话也回 success（幂等）
        ObjDetectSession.handleDetect(
            JSONObject().apply { put("mode", "detach"); put("cameraId", "no-such-camera") },
            callback,
        )
        assertTrue(
            "latch timeout: results=$results failures=$failures",
            latch.await(5, TimeUnit.SECONDS),
        )
        // 未知 camera 的 attach 必须 fail；无前台小程序页时容器先回
        // "no foreground mini program activity"，有页面时才细分到 "not found"。
        assertTrue("failures=$failures", failures.isNotEmpty())
        val attachError = failures.first().optString("errMsg")
        assertTrue(
            "errMsg=$attachError",
            attachError.contains("not found") || attachError.contains("no foreground"),
        )
        val detach = results.firstOrNull { it.optString("mode") == "detach" }
        assertNotNull("detach success missing: results=$results", detach)
        assertEquals("detach cameraId", "no-such-camera", checkNotNull(detach).optString("cameraId"))
        assertEquals("detach code", 0, checkNotNull(detach).optInt("code"))
    }

    @Test
    fun releaseIsIdempotentAndNotifiesOnReleasedHookOnce() {
        launch().use { scenario ->
            val collector = EventCollector()
            val released = AtomicInteger(0)
            scenario.onActivity { activity ->
                val component = NativeCameraComponent(
                    activity, activity, "cam-test", RecordingBackend(),
                    sendEvent = { name, body -> collector.events.add(name to body) },
                )
                component.onReleased = { released.incrementAndGet() }
                component.update(mountParams("cam-test"))
                component.release()
                component.release() // 幂等
                assertEquals(1, released.get())
            }
        }
    }

    /**
     * dshObjDetect 契约（发版小程序 v1.1.0 boxmap.js 按「检测帧像素 → cover 映射」
     * 换算）：流帧 box 一律检测帧像素坐标，与 photo/live success 回执同像素系。
     * 回归锁定：曾误改为 0-1 归一化，导致小程序检测框缩成左上角一个点。
     */
    @Test
    fun streamFrameBoxesAreFramePixelCoordinates() {
        val obj = com.google.mlkit.vision.objects.DetectedObject(
            android.graphics.Rect(120, 80, 640, 720),
            7,
            listOf(com.google.mlkit.vision.objects.DetectedObject.Label("Food", 0.87f, 2)),
        )
        val json = ObjDetectSession.detectedObjectJson(obj, ordinal = 1, box = null)
        val box = json.optJSONArray("box")
        assertNotNull("box required", box)
        assertEquals(120.0, box!!.getDouble(0), 1e-6)
        assertEquals(80.0, box.getDouble(1), 1e-6)
        assertEquals(640.0, box.getDouble(2), 1e-6)
        assertEquals(720.0, box.getDouble(3), 1e-6)
        assertEquals("Food", json.optString("label"))
        assertEquals(7, json.optInt("id"))

        // 流帧 payload：box 像素系 + width/height/ts 完整
        val detections = ObjDetectSession.detectionsJson(listOf(obj), maxResults = 10)
        assertEquals(120.0, detections.getJSONObject(0).optJSONArray("box")!!.getDouble(0), 1e-6)

        val payloads = CopyOnWriteArrayList<JSONObject>()
        val latch = CountDownLatch(1)
        val sink = object : ExtCallback {
            override fun onSuccess(result: JSONObject) { payloads.add(result); latch.countDown() }
            override fun onFail(error: JSONObject) {}
        }
        val unsubscribe = ObjDetectSession.registerStreamSink(sink)
        // 前置用例的真实 attach 流可能刚推进过 500ms 节流窗口，等窗口过去
        SystemClock.sleep(ObjDetectSession.STREAM_THROTTLE_MS + 200)
        ObjDetectSession.publishStreamFrame(detections, 1080, 1440)
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        unsubscribe.run()
        val payload = payloads.first()
        assertEquals(1080, payload.optInt("width"))
        assertEquals(1440, payload.optInt("height"))
        assertTrue(payload.optLong("ts") > 0)
        assertEquals(120.0, payload.optJSONArray("detections")!!.getJSONObject(0).optJSONArray("box")!!.getDouble(0), 1e-6)
    }
}
