package com.didi.dimina.ui.view.nativecomponent

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.FrameLayout
import androidx.annotation.MainThread
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import com.didi.dimina.common.LogUtils
import com.didi.dimina.common.PathUtils
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * `<camera>` 组件对宿主页面的最小依赖面：[com.didi.dimina.ui.container.DiminaActivity]
 * 实现；androidTest 用桩替身即可在普通 Activity 场景下验证权限拒绝、事件回传与
 * 参数更新（不依赖小程序容器初始化）。
 */
interface NativeCameraPage : LifecycleOwner {
    /** scope.camera 运行时权限申请；结果由宿主 onRequestPermissionsResult 转发回组件。 */
    fun requestCameraPermission(permission: String, requestCode: Int)

    /** 组件归属小程序 appId（拍照落沙盒 temp 根）；未知返回 null。 */
    fun cameraComponentAppId(): String?

    /** 显示旋转角（Surface.ROTATION_*）。 */
    fun cameraDisplayRotation(): Int
}

/**
 * `<camera>` 组件：CameraX 预览的同层渲染实现。
 *
 * presentation 交给页面 backend（WebViewUnderlayBackend 垫层合成，PreviewView 用
 * COMPATIBLE 模式即 TextureView 载体，与垫层/开洞合成兼容）；组件自身负责相机
 * 装配、运行时权限（scope.camera，拒绝回 binderror）、事件回传与 takePhoto/zoom。
 *
 * 事件（经宿主 sendEvent → WebView postMessage → fe 按 msg.id 过滤）：
 *   bindinitdone {id, maxZoom}  相机绑定成功（maxZoom 来自 ZoomState，兜底 1）
 *   binderror   {id, errMsg}    权限拒绝 / 相机初始化失败
 *   bindstop    {id}            相机停止（页面不可见或切后台）
 *
 * ImageAnalysis 常驻绑定（默认 no-op analyzer），为 dsh-objdetect 的 attach 检测
 * 模式预留挂点：[attachStreamAnalyzer] / [detachStreamAnalyzer]。组件销毁经
 * [onReleased] 通知外部（objdetect 会话）自动解绑，组件不反向依赖 ext 包。
 */
@SuppressLint("ViewConstructor")
@MainThread
class NativeCameraComponent(
    context: Context,
    private val page: NativeCameraPage,
    val id: String,
    private val backend: NativeComponentBackend,
    private val sendEvent: (eventName: String, body: JSONObject) -> Unit,
    permissionCheck: (Context, String) -> Int = { ctx, permission ->
        ContextCompat.checkSelfPermission(ctx, permission)
    },
) : FrameLayout(context), NativeComponent, DefaultLifecycleObserver {

    override val type = CAMERA_TYPE
    override val view: android.view.View get() = this

    /** 组件销毁时回调（attach 检测会话借此自动解绑）。主线程触发。 */
    var onReleased: (() -> Unit)? = null

    /**
     * 预览载体用 TextureView + 手动 SurfaceTexture 供给（照 ObjDetectActivity 的
     * 已验证通路）：PreviewView 的自动 surface 通路在本仓垫层/直接挂载两种场景
     * 均渲染黑屏（真机 P0 + 模拟器 PixelCopy 复现；CAMERA日志 STREAMING 但内容
     * 不上屏），手动 provideSurface 通路则真机/模拟器双验证画面正常。
     */
    private var pendingSurfaceRequest: androidx.camera.core.SurfaceRequest? = null
    private var previewResolution: android.util.Size? = null
    private var centerCrop = true

    private val surfaceListener = object : android.view.TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
            pendingSurfaceRequest?.let { request ->
                pendingSurfaceRequest = null
                provideSurface(request, st)
            }
            applyPreviewTransform()
        }

        override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
            applyPreviewTransform()
        }

        override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean = true

        override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) = Unit
    }

    private val previewTexture = android.view.TextureView(context).apply {
        surfaceTextureListener = surfaceListener
        // View 尺寸变化（rect 更新/比例切换）不触发 onSurfaceTextureSizeChanged（那是
        // SurfaceTexture 缓冲尺寸的回调），必须在 View 布局完成后重算 transform，否则
        // transform 按旧尺寸算、画面和容器错位（真机实锤：预览未占满 + 检测框飘位）。
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            post { applyPreviewTransform() }
        }
    }

    private fun provideSurface(request: androidx.camera.core.SurfaceRequest, st: android.graphics.SurfaceTexture) {
        previewResolution = request.resolution
        st.setDefaultBufferSize(request.resolution.width, request.resolution.height)
        // CameraX 官方入口：旋转角 + cropRect 从 TransformationInfo 拿（对标 PreviewView
        // 的 PreviewTransformation），这是传感器→显示方向的唯一事实源，不能自己猜。
        request.setTransformationInfoListener(mainExecutor) { info ->
            previewRotationDegrees = info.rotationDegrees
            previewCropRect = info.cropRect
            applyPreviewTransform()
        }
        applyPreviewTransform()
        val surface = android.view.Surface(st)
        request.provideSurface(surface, mainExecutor) { surface.release() }
    }

    private var previewRotationDegrees: Int = 0
    private var previewCropRect: android.graphics.Rect? = null

    // ------------------------------------------------------------------
    // 调试桩：内容可控的假相机流（debug.dimina.cameraStub=1）
    // ------------------------------------------------------------------

    private fun cameraStubEnabled(): Boolean = try {
        // SystemProperties 是隐藏 API，反射读；任何失败都当关（桩只在显式打开时生效）
        val sp = Class.forName("android.os.SystemProperties")
        (sp.getMethod("getInt", String::class.java, Int::class.javaPrimitiveType)
            .invoke(null, "debug.dimina.cameraStub", 0) as Int) == 1
    } catch (e: Throwable) {
        false
    }

    private val stubRunnable = object : Runnable {
        override fun run() {
            if (released || !cameraStubEnabled()) return
            drawStubFrame()
            mainHandler.postDelayed(this, 33L)
        }
    }

    private fun stubRenderLoop() {
        mainHandler.removeCallbacks(stubRunnable)
        mainHandler.post(stubRunnable)
    }

    /**
     * 画一帧桩画面到预览 SurfaceTexture。**按传感器原始方向画**（横向 1600x1200），
     * 图内文字是"躺着"的——正确的话经 transform 旋转 90° 后在屏幕上应该读得正。
     * 标记设计（一眼判旋转对错）：
     *   - 大字「TOP」在 buffer 右侧 → 旋转 90° 后应出现在屏幕**顶部**且字是正的
     *   - 四角色块：buffer 左上红 / 右上绿 / 右下蓝 / 左下黄
     *     正确旋转 90° 后屏幕应为：左上绿 / 右上蓝 / 右下黄 / 左下红
     *   - 红色对角线从 buffer 左上到右下 → 旋转后应从屏幕右上到左下
     */
    private fun drawStubFrame() {
        if (!previewTexture.isAvailable) return
        val st = previewTexture.surfaceTexture ?: return
        val bw = previewResolution?.width ?: 1600
        val bh = previewResolution?.height ?: 1200
        st.setDefaultBufferSize(bw, bh)
        // lockCanvas 是 Surface 的能力，包一层 Surface 往同一个 SurfaceTexture 画
        val surface = android.view.Surface(st)
        try {
            // 必须走硬件 canvas（API 26+）：lockCanvas 软件路径不应用 TextureView transform
            // 也不触发 onSurfaceTextureUpdated，用它画桩验不出旋转/缩放（2026-12-17 实锤）。
            val canvas = if (android.os.Build.VERSION.SDK_INT >= 26) {
                surface.lockHardwareCanvas()
            } else {
                surface.lockCanvas(null)
            } ?: run { surface.release(); return }
            try {
                canvas.drawColor(android.graphics.Color.rgb(30, 30, 30))
                val w = canvas.width.toFloat()
                val h = canvas.height.toFloat()
                // 四角色块（buffer 坐标系）
                val s = 160f
                val p = android.graphics.Paint()
                p.color = android.graphics.Color.RED; canvas.drawRect(0f, 0f, s, s, p)          // buffer 左上
                p.color = android.graphics.Color.GREEN; canvas.drawRect(w - s, 0f, w, s, p)       // buffer 右上
                p.color = android.graphics.Color.BLUE; canvas.drawRect(w - s, h - s, w, h, p)     // buffer 右下
                p.color = android.graphics.Color.YELLOW; canvas.drawRect(0f, h - s, s, h, p)      // buffer 左下
                // 红色对角线
                p.color = android.graphics.Color.RED; p.strokeWidth = 12f
                canvas.drawLine(0f, 0f, w, h, p)
                // 绿色边框标出 buffer 边界（验缩放是否满宽：边框应贴容器边）
                p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = 16f
                p.color = android.graphics.Color.GREEN
                canvas.drawRect(8f, 8f, w - 8f, h - 8f, p)
                // 大字 TOP 在 buffer 右侧中部（旋转 90° 后到屏幕顶部）
                val tp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = android.graphics.Color.WHITE; textSize = 220f; textAlign = android.graphics.Paint.Align.CENTER
                }
                canvas.save()
                canvas.rotate(90f, w * 0.72f, h * 0.5f) // 文字在 buffer 里先转 90°，经 transform 再转 90° = 屏幕上正向
                canvas.drawText("TOP", w * 0.72f, h * 0.5f + 70f, tp)
                canvas.restore()
                canvas.drawText("L", 120f, h * 0.5f, tp)   // buffer 左边
                canvas.drawText("R", w - 120f, h * 0.5f, tp) // buffer 右边
            } finally {
                surface.unlockCanvasAndPost(canvas)
                surface.release()
            }
        } catch (e: Exception) {
            android.util.Log.w("CameraTransform", "stub draw failed: ${e.message}")
        }
    }

    /**
     * centerCrop→FILL_CENTER（max 缩放居中裁切）/ fit→FIT_CENTER（min 缩放居中）。
     *
     * 算法对标 CameraX PreviewView.PreviewTransformation：
     *   ① 拿 CameraX 的 cropRect（buffer 内的有效成像区）和 rotationDegrees（传感器→显示旋转）
     *   ② 算出旋转后落在 View 上的「画面尺寸」（90/270 时宽高互换）
     *   ③ 用 setPolyToPoly 把 cropRect 四角映射到 View 内居中的目标矩形（旋转在映射里完成）
     *
     * 真机 P0 教训（2026-12-17）：之前直接拿 sensor 原始 1600×1200 算 scale 且 setTransform
     * 整个替换，竖屏下画面只占 75% 宽、检测框整体飘位——根因是没处理 90° 旋转。
     */
    /**
     * 预览变换——只用 TextureView.setTransform（buffer 像素 → View 坐标），一步完成旋转+cover。
     *
     * 为什么不用 View 级 rotation/scale（2026-12-17 桩画面实锤）：TextureView 内容通过
     * SurfaceTexture 独立合成，View 级 rotation/scaleX/Y 只影响 View 的框、不变换内容
     * （属性读回全对、像素探针证明内容原始方向、屏幕截图不转）。
     *
     * 为什么之前 setTransform「看起来不生效」：那时桩没调 applyPreviewTransform（桩不走
     * CameraX surfaceProvider），验的是无 transform 画面——假结论。桩修好后 setTransform
     * 是正确路径（CameraX 官方 PreviewTransformation 也是算矩阵给 TextureView）。
     *
     * 算法（setPolyToPoly 四角映射，旋转在映射里完成）：
     *   ① 旋转后有效尺寸 ew×eh（90/270 时 crop 宽高互换）
     *   ② cover：scale = max(vw/ew, vh/eh)，居中矩形 dw×dh @(dx,dy)
     *   ③ crop 四角 → 旋转后对应的目标四角
     */
    private fun applyPreviewTransform() {
        if (!previewTexture.isAvailable) return
        val size = previewResolution ?: return
        val vw = previewTexture.width.toFloat()
        val vh = previewTexture.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val crop = previewCropRect ?: android.graphics.Rect(0, 0, size.width, size.height)
        val swap = previewRotationDegrees == 90 || previewRotationDegrees == 270
        val ew = if (swap) crop.height().toFloat() else crop.width().toFloat()
        val eh = if (swap) crop.width().toFloat() else crop.height().toFloat()
        val scale = if (centerCrop) maxOf(vw / ew, vh / eh) else minOf(vw / ew, vh / eh)
        val dw = ew * scale
        val dh = eh * scale
        val dx = (vw - dw) / 2f
        val dy = (vh - dh) / 2f
        // cropRect 四角（buffer 像素）：左上、右上、右下、左下
        val src = floatArrayOf(
            crop.left.toFloat(), crop.top.toFloat(),
            crop.right.toFloat(), crop.top.toFloat(),
            crop.right.toFloat(), crop.bottom.toFloat(),
            crop.left.toFloat(), crop.bottom.toFloat(),
        )
        // 目标四角：按旋转角重排（90° 顺时针：buffer 左上→屏幕右上，依次）
        val dst = when (previewRotationDegrees) {
            90 -> floatArrayOf(dx + dw, dy, dx + dw, dy + dh, dx, dy + dh, dx, dy)
            180 -> floatArrayOf(dx + dw, dy + dh, dx, dy + dh, dx, dy, dx + dw, dy)
            270 -> floatArrayOf(dx, dy + dh, dx, dy, dx + dw, dy, dx + dw, dy + dh)
            else -> floatArrayOf(dx, dy, dx + dw, dy, dx + dw, dy + dh, dx, dy + dh)
        }
        val m = android.graphics.Matrix()
        m.setPolyToPoly(src, 0, dst, 0, 4)
        previewTexture.setTransform(m)
        // View 级变换清零（之前实验残留，必须归零否则叠加）
        previewTexture.rotation = 0f
        previewTexture.scaleX = 1f
        previewTexture.scaleY = 1f
        android.util.Log.i("CameraTransform", "buf=${size.width}x${size.height} rot=$previewRotationDegrees eff=${ew.toInt()}x${eh.toInt()} view=${previewTexture.width}x${previewTexture.height} scale=$scale")
        previewTexture.post {
            val bmp = previewTexture.getBitmap(540, 405) ?: return@post
            fun px(x: Int, y: Int): String { val c = bmp.getPixel(x, y); return when {
                android.graphics.Color.red(c) > 180 && android.graphics.Color.green(c) < 100 -> "红"
                android.graphics.Color.green(c) > 180 && android.graphics.Color.red(c) < 100 -> "绿"
                android.graphics.Color.blue(c) > 180 && android.graphics.Color.red(c) < 100 -> "蓝"
                android.graphics.Color.red(c) > 180 && android.graphics.Color.green(c) > 180 -> "黄"
                else -> "深" } }
            val s = 30
            android.util.Log.i("CameraTransform", "probe 左上=${px(s, s)} 右上=${px(bmp.width - s, s)} 右下=${px(bmp.width - s, bmp.height - s)} 左下=${px(s, bmp.height - s)} | 应为 绿/蓝/黄/红")
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor: Executor by lazy { ContextCompat.getMainExecutor(context) }
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val photoExecutor = Executors.newSingleThreadExecutor()

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var activePreview: Preview? = null
    private var activeAnalysis: ImageAnalysis? = null
    private var activeCapture: ImageCapture? = null

    /** no-op analyzer：ImageAnalysis 常驻绑定的占位，attach 模式会替换成检测器。 */
    private val idleAnalyzer = ImageAnalysis.Analyzer { imageProxy -> imageProxy.close() }
    private var attachedAnalyzer: ImageAnalysis.Analyzer? = null

    // 组件参数（与 fe Camera.vue getNativeParams() 对齐）
    private var devicePosition = "back"
    private var resolution = "medium"
    private var flash = "auto"

    private var permissionRequested = false
    private var permissionGranted = false
    private var permissionDenied = false

    /**
     * 权限判定：默认走系统检查；androidTest 传 denied 桩
     * （uiAutomation.revokeRuntimePermission 会杀掉测试进程，测试体内不能用）。
     */
    private val permissionChecker = permissionCheck
    private var bindStarted = false
    private var bindRetried = false
    private var presented = false
    private var boundOnce = false
    private var stopped = true
    private var released = false
    private var initReported = false
    private var maxZoomRatio = 1.0
    private var errorRebound = false
    private val permissionRequestCode: Int = acquirePermissionRequestCode()

    private val zoomStateObserver = Observer<ZoomState> { state ->
        maxZoomRatio = state.maxZoomRatio.toDouble().coerceAtLeast(1.0)
        reportInitIfNeeded()
    }

    /** 相机运行中报错（session 配置超时/被系统回收）时重绑一次自愈，仅一次防死循环。 */
    private val cameraStateObserver = Observer<androidx.camera.core.CameraState> { state ->
        val error = state.error ?: return@Observer
        if (released || errorRebound || bindStarted) return@Observer
        errorRebound = true
        LogUtils.e(TAG, "camera[$id] runtime error, rebinding once: $error")
        restartBinding()
    }

    init {
        setBackgroundColor(android.graphics.Color.BLACK)
        addView(
            previewTexture,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER),
        )
        page.lifecycle.addObserver(this)
        ensurePermission()
    }

    // ------------------------------------------------------------------
    // NativeComponent
    // ------------------------------------------------------------------

    override fun update(params: JSONObject) {
        if (released) return
        NativeComponentLayout.from(params)?.let { backend.updateLayout(id, it) }

        centerCrop = params.optBoolean("centerCrop", true)
        applyPreviewTransform()

        val nextPosition = params.optString("devicePosition", devicePosition)
            .takeIf { it == "front" || it == "back" } ?: devicePosition
        val nextResolution = params.optString("resolution", resolution)
            .takeIf { it in RESOLUTION_LEVELS } ?: resolution
        val nextFlash = params.optString("flash", flash)

        var needsRebind = false
        if (nextPosition != devicePosition) {
            devicePosition = nextPosition
            needsRebind = true
        }
        if (nextResolution != resolution) {
            resolution = nextResolution
            needsRebind = true
        }
        val flashChanged = nextFlash != flash
        flash = nextFlash

        if (needsRebind && boundOnce) {
            // 相机选择器/分辨率变化：重建用例重新绑定，已挂的检测分析器随之恢复。
            restartBinding()
        } else if (flashChanged && camera != null) {
            applyFlash()
        }
    }

    override fun onVisibilityChanged(visible: Boolean) {
        if (released) return
        presented = visible
        syncLifecycle()
    }

    override fun onResume(owner: LifecycleOwner) {
        syncLifecycle()
    }

    override fun onPause(owner: LifecycleOwner) {
        syncLifecycle()
    }

    override fun release() {
        if (released) return
        released = true
        page.lifecycle.removeObserver(this)
        permissionRequests.remove(permissionRequestCode)
        unbindCamera(sendStop = false)
        cameraProvider = null
        analysisExecutor.shutdown()
        photoExecutor.shutdown()
        removeAllViews()
        onReleased?.invoke()
        onReleased = null
    }

    // ------------------------------------------------------------------
    // 权限（scope.camera 运行时申请，拒绝回 binderror；参考 ObjDetectActivity）
    // ------------------------------------------------------------------

    private fun ensurePermission() {
        if (permissionGranted || permissionDenied || permissionRequested) return
        permissionRequested = true
        if (
            permissionChecker(context, CAMERA_PERMISSION)
            == PackageManager.PERMISSION_GRANTED
        ) {
            permissionRequested = false
            onPermissionResult(granted = true)
        } else {
            permissionRequests[permissionRequestCode] = this
            page.requestCameraPermission(CAMERA_PERMISSION, permissionRequestCode)
        }
    }

    private fun onPermissionResult(granted: Boolean) {
        permissionRequested = false
        if (released) return
        if (granted) {
            permissionGranted = true
            syncLifecycle()
        } else {
            permissionDenied = true
            reportError("camera permission denied")
        }
    }

    // ------------------------------------------------------------------
    // 相机装配（可见性 × 生命周期 × 权限三条件收敛）
    // ------------------------------------------------------------------

    private fun syncLifecycle() {
        if (released) return
        val shouldRun = presented
            && permissionGranted
            && page.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        if (shouldRun) ensureBound() else unbindCamera(sendStop = true)
    }

    private fun ensureBound() {
        if (bindStarted || camera != null) return
        // 调试桩（adb shell setprop debug.dimina.cameraStub 1）：不绑真相机，直接往预览
        // SurfaceTexture 画带方向标记的测试图，用来肉眼验证 transform 的旋转/缩放/居中——
        // 镜头盖着全黑时根本验不出方向，必须用内容可控的桩（2026-12-17 用户点破）。
        // 桩模拟真机形态：buffer 横向 1600x1200 + 旋转 90°，与真实后摄一致。
        if (cameraStubEnabled()) {
            bindStarted = false
            camera = null
            previewResolution = android.util.Size(1600, 1200)
            previewRotationDegrees = 90
            previewCropRect = android.graphics.Rect(0, 0, 1600, 1200)
            stubRenderLoop()
            // 桩不经过 CameraX 的 surfaceProvider → provideSurface → applyPreviewTransform，
            // 必须在这里手动应用（等 View 布局好），否则桩画面是「无 transform」的——
            // 之前几轮拿它验 transform 全是假结论（2026-12-17 实锤）。
            mainHandler.post { applyPreviewTransform() }
            stopped = false
            boundOnce = true
            mainHandler.post { reportInitIfNeeded(force = true) }
            return
        }
        bindStarted = true
        val future = ProcessCameraProvider.getInstance(context.applicationContext)
        future.addListener({
            if (released || !presented || !permissionGranted) {
                bindStarted = false
                return@addListener
            }
            try {
                val provider = future.get()
                cameraProvider = provider
                val rotation = displayRotation()
                val preview = buildPreview().also { it.targetRotation = rotation }
                val analysis = buildAnalysis().also {
                    // attach 检测会话挂过的分析器随重建恢复；否则回到 no-op 占位。
                    it.setAnalyzer(analysisExecutor, attachedAnalyzer ?: idleAnalyzer)
                    it.targetRotation = rotation
                }
                val capture = buildCapture().also { it.targetRotation = rotation }

                provider.unbindAll()
                val selector = if (devicePosition == "front") {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
                val bound = provider.bindToLifecycle(page, selector, preview, analysis, capture)
                camera = bound
                activePreview = preview
                activeAnalysis = analysis
                activeCapture = capture
                stopped = false
                bindStarted = false
                bindRetried = false
                boundOnce = true
                bound.cameraInfo.zoomState?.observe(page, zoomStateObserver)
                bound.cameraInfo.cameraState?.observe(page, cameraStateObserver)
                applyFlash()
                reportInitIfNeeded()
                // ZoomState 是异步流：个别设备首值迟滞，兜底补发 initdone。
                mainHandler.postDelayed({ reportInitIfNeeded(force = true) }, INIT_FALLBACK_MS)
            } catch (e: Exception) {
                bindStarted = false
                LogUtils.e(TAG, "bind camera failed: ${e.message}")
                // 首绑失败重试一次（CameraX 初始化竞态/设备慢启动），仍失败才回 binderror。
                if (!bindRetried) {
                    bindRetried = true
                    mainHandler.postDelayed({ if (!released) ensureBound() }, BIND_RETRY_DELAY_MS)
                } else {
                    reportError("camera init failed: ${e.message ?: "unknown"}")
                }
            }
        }, mainExecutor)
    }

    private fun restartBinding() {
        if (released) return
        unbindCamera(sendStop = true)
        ensureBound()
    }

    private fun unbindCamera(sendStop: Boolean) {
        val hadStream = !stopped
        mainHandler.removeCallbacksAndMessages(null)
        camera?.cameraInfo?.zoomState?.removeObserver(zoomStateObserver)
        camera?.cameraInfo?.cameraState?.removeObserver(cameraStateObserver)
        camera = null
        activePreview = null
        activeAnalysis = null
        activeCapture = null
        initReported = false
        bindStarted = false
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            LogUtils.e(TAG, "unbind camera failed: ${e.message}")
        }
        if (sendStop && hadStream && boundOnce) {
            stopped = true
            sendEvent(BIND_STOP, baseBody())
        }
    }

    private fun applyFlash() {
        val bound = camera ?: return
        when (flash) {
            "torch" -> {
                bound.cameraControl.enableTorch(true)
                activeCapture?.flashMode = ImageCapture.FLASH_MODE_OFF
            }
            "on" -> {
                bound.cameraControl.enableTorch(false)
                activeCapture?.flashMode = ImageCapture.FLASH_MODE_ON
            }
            "off" -> {
                bound.cameraControl.enableTorch(false)
                activeCapture?.flashMode = ImageCapture.FLASH_MODE_OFF
            }
            else -> {
                bound.cameraControl.enableTorch(false)
                activeCapture?.flashMode = ImageCapture.FLASH_MODE_AUTO
            }
        }
    }

    private fun buildPreview(): Preview = Preview.Builder().build().also {
        it.setSurfaceProvider { request ->
            val texture = if (previewTexture.isAvailable) previewTexture.surfaceTexture else null
            if (texture == null) {
                pendingSurfaceRequest = request
            } else {
                provideSurface(request, texture)
            }
        }
    }

    private fun buildAnalysis(): ImageAnalysis = ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .build()

    /**
     * ImageCapture 用 MINIMIZE_LATENCY + 默认分辨率（对齐 ObjDetectActivity 先例）：
     * MAXIMIZE_QUALITY/高分辨率策略在部分虚拟相机上会拖垮 surface 配置（超时
     * 5s 直接 error），拍照尺寸/质量由 [takePhoto] 的 quality 重编码兜底。
     */
    private fun buildCapture(): ImageCapture = ImageCapture.Builder()
        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        .build()


    private fun displayRotation(): Int = page.cameraDisplayRotation()

    private fun reportInitIfNeeded(force: Boolean = false) {
        if (released || initReported) return
        if (!force && camera == null) return
        initReported = true
        sendEvent(BIND_INIT_DONE, baseBody().put("maxZoom", maxZoomRatio))
    }

    private fun reportError(message: String) {
        if (released) return
        LogUtils.e(TAG, "camera[$id] error: $message")
        sendEvent(BIND_ERROR, baseBody().put("errMsg", "camera:fail $message"))
    }

    private fun baseBody(): JSONObject = JSONObject().put("id", id)

    // ------------------------------------------------------------------
    // attach 检测挂点（dsh-objdetect attach 模式复用常驻 ImageAnalysis）
    // ------------------------------------------------------------------

    /** attach 检测模式关心的运行态：相机已授权且正在出流。 */
    val isRunning: Boolean
        get() = !released && permissionGranted && camera != null && !stopped

    fun currentAnalysis(): ImageAnalysis? = activeAnalysis

    /**
     * 把外部检测器挂到常驻 ImageAnalysis 上。相机未就绪时返回 false（调用方回 fail）。
     * 重复 attach 以新 analyzer 为准；rebind 后自动恢复。
     */
    fun attachStreamAnalyzer(analyzer: ImageAnalysis.Analyzer): Boolean {
        if (released || !isRunning) return false
        attachedAnalyzer = analyzer
        activeAnalysis?.setAnalyzer(analysisExecutor, analyzer)
        return true
    }

    fun detachStreamAnalyzer() {
        if (released) return
        attachedAnalyzer = null
        activeAnalysis?.setAnalyzer(analysisExecutor, idleAnalyzer)
    }

    // ------------------------------------------------------------------
    // CameraContext API（takePhoto / zoom，经 NativeComponentHost 路由）
    // ------------------------------------------------------------------

    /**
     * 拍照落盘到调用方小程序沙盒 temp 根，回调 (tempImagePath, width, height)。
     * quality: high=原图（保留 EXIF）；normal/low 旋正重编码（85/60，无 EXIF，upright 像素系）。
     */
    fun takePhoto(quality: String, callback: (Result<JSONObject>) -> Unit) {
        if (released) {
            callback(Result.failure(IllegalStateException("camera released")))
            return
        }
        val capture = activeCapture
        if (capture == null || camera == null) {
            callback(Result.failure(IllegalStateException("camera not ready")))
            return
        }
        val tempRoot = try {
            PathUtils.appTempRoot(context.applicationContext, page.cameraComponentAppId() ?: "")
        } catch (e: Exception) {
            null
        }
        if (tempRoot == null) {
            callback(Result.failure(IllegalStateException("cannot resolve mini program sandbox")))
            return
        }
        val outFile = File(tempRoot, "camera_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(outFile).build()
        capture.takePicture(
            options,
            photoExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    photoExecutor.execute { deliverPhoto(outFile, quality, callback) }
                }

                override fun onError(exception: ImageCaptureException) {
                    LogUtils.e(TAG, "takePhoto failed: ${exception.message}")
                    outFile.delete()
                    mainHandler.post {
                        callback(Result.failure(IllegalStateException("capture failed: ${exception.message ?: "unknown"}")))
                    }
                }
            },
        )
    }

    private fun deliverPhoto(file: File, quality: String, callback: (Result<JSONObject>) -> Unit) {
        try {
            if (quality != "high") {
                // normal/low：EXIF 旋正解码后重编码，文件与返回尺寸同为 upright 像素系。
                val upright = decodeUprightBitmap(file)
                if (upright != null) {
                    FileOutputStream(file).use { out ->
                        upright.second.compress(
                            Bitmap.CompressFormat.JPEG,
                            if (quality == "low") PHOTO_JPEG_QUALITY_LOW else PHOTO_JPEG_QUALITY_NORMAL,
                            out,
                        )
                    }
                    upright.second.recycle()
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                file.delete()
                mainHandler.post { callback(Result.failure(IllegalStateException("photo decode failed"))) }
                return
            }
            val degrees = readExifDegrees(file)
            val swap = degrees == 90 || degrees == 270
            val width = if (swap) bounds.outHeight else bounds.outWidth
            val height = if (swap) bounds.outWidth else bounds.outHeight
            val result = JSONObject()
                .put("tempImagePath", PathUtils.pathToVirtual(file))
                .put("width", width)
                .put("height", height)
            mainHandler.post { callback(Result.success(result)) }
        } catch (e: Exception) {
            LogUtils.e(TAG, "deliver photo failed: ${e.message}")
            mainHandler.post { callback(Result.failure(IllegalStateException("photo write failed"))) }
        }
    }

    /** setZoomRatio，返回实际值与 maxZoom（对齐微信 res.zoom/maxZoom 语义）。 */
    fun zoom(requestedZoom: Double, callback: (Result<JSONObject>) -> Unit) {
        if (released) {
            callback(Result.failure(IllegalStateException("camera released")))
            return
        }
        val bound = camera
        if (bound == null) {
            callback(Result.failure(IllegalStateException("camera not ready")))
            return
        }
        val maxZoom = bound.cameraInfo.zoomState?.value?.maxZoomRatio?.toDouble() ?: 1.0
        val clamped = requestedZoom.coerceIn(1.0, maxZoom.coerceAtLeast(1.0))
        bound.cameraControl.setZoomRatio(clamped.toFloat())
        callback(
            Result.success(
                JSONObject().put("zoom", clamped).put("maxZoom", maxZoom),
            ),
        )
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private fun decodeUprightBitmap(file: File): Pair<Int, Bitmap>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val exifDegrees = readExifDegrees(file)
        val swap = exifDegrees == 90 || exifDegrees == 270
        val rawWidth = if (swap) bounds.outHeight else bounds.outWidth
        val rawHeight = if (swap) bounds.outWidth else bounds.outHeight
        val maxSide = 2048
        var sample = 1
        while (maxOf(rawWidth, rawHeight) / sample > maxSide) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
        val bitmap = if (exifDegrees == 0) raw else rotate(raw, exifDegrees)
        val width = if (swap) bitmap.height else bitmap.width
        return width to bitmap
    }

    private fun readExifDegrees(file: File): Int {
        return try {
            when (
                ExifInterface(file.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            ) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (e: Exception) {
            0
        }
    }

    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
        val matrix = android.graphics.Matrix().apply { postRotate(degrees.toFloat()) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    companion object {
        private const val TAG = "NativeCameraComponent"
        const val CAMERA_TYPE = "native/camera"

        /** 组件 mount 使用的 Android 权限（与 objdetect live 共用 CAMERA 权限声明）。 */
        const val CAMERA_PERMISSION = android.Manifest.permission.CAMERA

        const val BIND_INIT_DONE = "bindinitdone"
        const val BIND_ERROR = "binderror"
        const val BIND_STOP = "bindstop"

        private const val BIND_RETRY_DELAY_MS = 400L
        private const val INIT_FALLBACK_MS = 600L
        private const val PHOTO_JPEG_QUALITY_NORMAL = 85
        private const val PHOTO_JPEG_QUALITY_LOW = 60
        private val RESOLUTION_LEVELS = setOf("low", "medium", "high")

        private const val REQUEST_CODE_BASE = 0x0CA3
        private val requestCodeSeed = AtomicInteger(REQUEST_CODE_BASE)
        private val permissionRequests = mutableMapOf<Int, NativeCameraComponent>()

        /**
         * 组件不是 Activity，无法 registerForActivityResult（创建时机在 CREATED 之后），
         * 走经典 requestPermissions + 请求码分发表；每个组件一个请求码，多 camera 并存
         * 不串扰。DiminaActivity 在 onRequestPermissionsResult 里转发到
         * [dispatchPermissionResult]。
         */
        private fun acquirePermissionRequestCode(): Int {
            var code = requestCodeSeed.incrementAndGet() and 0xFFFF
            while (permissionRequests.containsKey(code)) {
                code = (code + 1) and 0xFFFF
            }
            return code
        }

        /** 由 DiminaActivity.onRequestPermissionsResult（主线程）转发。 */
        fun dispatchPermissionResult(requestCode: Int, granted: Boolean) {
            permissionRequests.remove(requestCode)?.onPermissionResult(granted)
        }
    }
}
