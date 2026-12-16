package com.didi.dimina.ext.objdetect

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.didi.dimina.common.LogUtils
import com.didi.dimina.common.PathUtils
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.ObjectDetectorOptionsBase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * dshObjDetect live 模式的原生全屏竖屏识别页（照 ScanCodeActivity 的结构搭）：
 * TextureView CameraX 预览 + ML Kit STREAM 检测（STREAM_MODE 自带 tracking，
 * 开分类）+ 原生 overlay 圆角框/标签 + 左上 ✕ + 底部中央〔定格识别〕。
 *
 * 结束路径统一「拍定格照 → 单帧识别 → 回 JS → finish」：
 *   - 〔定格识别〕/ ✕ / 系统返回都走同一条定格管线（契约：未定格关闭也回
 *     最近一帧 jpeg + 当时检测）；
 *   - 权限拒绝/相机初始化失败/拍照失败 → `{code:-1, errMsg:'dshObjDetect:fail …'}`。
 *
 * 定格照落在调用方小程序沙盒 temp 根（[ObjDetectSession.SNAPSHOT_PREFIX] 前缀），
 * 绝对路径经 snapshotPath 回 JS；WebView 的 difile:// 拦截只放行 temp/user 两个根，
 * 小程序 canvas/组件可直接渲染同一文件（snapshotDifile 附加字段）。
 *
 * overlay 坐标系：CameraX targetRotation 把缓冲内容转到竖屏方向，分析帧与预览帧
 * 同为 upright；按 FILL_CENTER（等比放大居中裁切）映射到 View 坐标。真机对齐属
 * QA 阶段验收项。
 */
class ObjDetectActivity : ComponentActivity() {

    private lateinit var textureView: TextureView
    private lateinit var overlayView: ObjDetectOverlayView
    private lateinit var captureButton: TextView

    private var maxResults = ObjDetectSession.DEFAULT_MAX_RESULTS
    private var classify = true
    private var snapshotDir: String? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var streamDetector: ObjectDetector? = null
    private var stillDetector: ObjectDetector? = null

    // 命名避开平台 Context.getMainExecutor()（同名属性 getter 会撞 JVM 签名）
    private val uiExecutor: Executor by lazy { ContextCompat.getMainExecutor(this) }
    private val analysisExecutor by lazy { Executors.newSingleThreadExecutor() }
    private val ioExecutor by lazy { Executors.newSingleThreadExecutor() }

    /** 最近一次预览 SurfaceRequest 的分辨率（upright 竖屏空间），驱动 FILL_CENTER。 */
    private var previewResolution: android.util.Size? = null

    /** 分析帧 upright 尺寸（上一帧回传），overlay 像素坐标映射基准。 */
    private var frameWidth = 0
    private var frameHeight = 0

    // 相机启动双条件收敛（QA 2026-12-15 实锤：texture available 先于权限授予到达时
    // 旧代码会无权限 bind → CameraX 打开失败 → catch 关页，表现为「首授后不自动进
    // 识别页」）。permissionGranted 与 surfaceReady 任一后到都触发 tryStartCamera。
    private var permissionGranted = false
    private var surfaceReady = false
    private var bindStarted = false
    private var bindRetried = false
    private var capturing = false
    private var reported = false

    private var pendingSurfaceRequest: SurfaceRequest? = null

    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                permissionGranted = true
                tryStartCamera()
            } else {
                finishWithError("camera permission denied")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        maxResults = intent.getIntExtra(EXTRA_MAX_RESULTS, ObjDetectSession.DEFAULT_MAX_RESULTS)
        classify = intent.getBooleanExtra(EXTRA_CLASSIFY, true)
        snapshotDir = intent.getStringExtra(EXTRA_SNAPSHOT_DIR)

        setContentView(buildContentView())
        ObjDetectSession.onLivePageStarted(this)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            permissionGranted = true
            tryStartCamera()
        } else {
            permissionRequest.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            LogUtils.e(TAG, "unbind camera failed: ${e.message}")
        }
        streamDetector?.close()
        stillDetector?.close()
        ObjDetectSession.onLivePageDestroyed(this)
    }

    // ------------------------------------------------------------------
    // UI（纯程序化 View，同 ScanCodeActivity 姿势）
    // ------------------------------------------------------------------

    private fun buildContentView(): FrameLayout {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        textureView = TextureView(this).apply {
            surfaceTextureListener = surfaceListener
        }
        root.addView(
            textureView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        overlayView = ObjDetectOverlayView(this)
        root.addView(
            overlayView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val closeButton = CloseButtonView(this).apply {
            setOnClickListener { freezeAndFinish() }
        }
        root.addView(
            closeButton,
            FrameLayout.LayoutParams(
                CLOSE_BUTTON_SIZE_DP.dp(),
                CLOSE_BUTTON_SIZE_DP.dp(),
                Gravity.TOP or Gravity.START,
            ).apply {
                leftMargin = CLOSE_BUTTON_SIDE_MARGIN_DP.dp()
                topMargin = statusBarInset() + CLOSE_BUTTON_TOP_MARGIN_DP.dp()
            },
        )

        captureButton = TextView(this).apply {
            text = CAPTURE_BUTTON_TEXT
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0xCC1F1F1F.toInt())
                cornerRadius = 24f * resources.displayMetrics.density
            }
            setOnClickListener { freezeAndFinish() }
        }
        root.addView(
            captureButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                CAPTURE_BUTTON_HEIGHT_DP.dp(),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply {
                leftMargin = CAPTURE_BUTTON_SIDE_MARGIN_DP.dp()
                rightMargin = CAPTURE_BUTTON_SIDE_MARGIN_DP.dp()
                bottomMargin = navBarInset() + CAPTURE_BUTTON_BOTTOM_MARGIN_DP.dp()
            },
        )

        return root
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            surfaceReady = true
            applyPreviewTransform()
            pendingSurfaceRequest?.let { request ->
                pendingSurfaceRequest = null
                provideSurface(request, surface)
            }
            tryStartCamera()
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            applyPreviewTransform()
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    private fun statusBarInset(): Int {
        return ViewCompat.getRootWindowInsets(window.decorView)
            ?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
    }

    private fun navBarInset(): Int {
        return ViewCompat.getRootWindowInsets(window.decorView)
            ?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).roundToInt()

    // ------------------------------------------------------------------
    // CameraX 装配
    // ------------------------------------------------------------------

    private fun tryStartCamera() {
        if (!permissionGranted || !surfaceReady || bindStarted) return
        bindStarted = true

        // 检测器先建好：streamDetector 会被逐帧复用（每帧建/关检测器是灾难）。
        streamDetector?.close()
        stillDetector?.close()
        streamDetector = ObjDetectSession.buildDetector(this, streaming = true, classify = classify)
        stillDetector = ObjDetectSession.buildDetector(this, streaming = false, classify = classify)

        val future = ProcessCameraProvider.getInstance(applicationContext)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                val rotation = displayRotation()

                val preview = Preview.Builder().setTargetRotation(rotation).build()
                preview.setSurfaceProvider { request ->
                    val texture = if (::textureView.isInitialized) textureView.surfaceTexture else null
                    if (texture == null) {
                        pendingSurfaceRequest = request
                    } else {
                        provideSurface(request, texture)
                    }
                }

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setTargetRotation(rotation)
                    .build()
                val streamDetectorReady = streamDetector
                if (streamDetectorReady == null) {
                    finishWithError("detector init failed")
                    return@addListener
                }
                analysis.setAnalyzer(
                    analysisExecutor,
                    ObjDetectAnalyzer(streamDetectorReady, uiExecutor, ::onStreamResults),
                )

                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setTargetRotation(rotation)
                    .build()
                imageCapture = capture

                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis, capture)
            } catch (e: Exception) {
                LogUtils.e(TAG, "bind camera failed: ${e.message}")
                // 首绑失败重试一次（CameraX 初始化竞态/仿真器慢启动）：延迟后重走
                // 双条件入口；仍失败才关页回 fail。
                if (!bindRetried) {
                    bindRetried = true
                    bindStarted = false
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                        { tryStartCamera() },
                        400L,
                    )
                } else {
                    finishWithError("camera init failed: ${e.message ?: "unknown"}")
                }
            }
        }, uiExecutor)
    }

    private fun provideSurface(request: SurfaceRequest, texture: SurfaceTexture) {
        previewResolution = request.resolution
        texture.setDefaultBufferSize(request.resolution.width, request.resolution.height)
        applyPreviewTransform()
        val surface = Surface(texture)
        request.provideSurface(surface, uiExecutor) { surface.release() }
    }

    private fun displayRotation(): Int {
        return if (android.os.Build.VERSION.SDK_INT >= 30) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
    }

    /** FILL_CENTER：等比放大至盖满 View，居中裁切（与 overlay 映射同一套数学）。 */
    private fun applyPreviewTransform() {
        if (!::textureView.isInitialized) return
        val size = previewResolution ?: return
        val viewWidth = textureView.width.toFloat()
        val viewHeight = textureView.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return
        val scale = max(viewWidth / size.width, viewHeight / size.height)
        val matrix = Matrix()
        matrix.setScale(scale, scale)
        matrix.postTranslate(
            (viewWidth - size.width * scale) / 2f,
            (viewHeight - size.height * scale) / 2f,
        )
        textureView.setTransform(matrix)
    }

    // ------------------------------------------------------------------
    // STREAM 检测结果（主线程回调）
    // ------------------------------------------------------------------

    private fun onStreamResults(objects: List<DetectedObject>, width: Int, height: Int) {
        frameWidth = width
        frameHeight = height
        overlayView.submit(
            objects.map { obj -> MappedBox(mapToView(obj.boundingBox), describeObject(obj)) },
        )
        // 契约：流帧 box 一律像素系（检测帧像素坐标），与 success 回执一致。
        val normalized = JSONArray()
        for ((index, obj) in objects.take(maxResults).withIndex()) {
            normalized.put(ObjDetectSession.detectedObjectJson(obj, ordinal = index + 1, box = null))
        }
        ObjDetectSession.publishStreamFrame(normalized, frameWidth, frameHeight)
    }

    private fun describeObject(obj: DetectedObject): BoxLabel {
        val label = obj.labels.maxByOrNull { it.confidence }
        return when {
            label != null ->
                BoxLabel("${ObjDetectSession.zhLabelOf(label)} ${(label.confidence * 100).roundToInt()}%", true)
            obj.trackingId != null -> BoxLabel("物体#${obj.trackingId}", false)
            else -> BoxLabel("物体", false)
        }
    }

    /** 分析帧 upright 像素坐标 → 预览 View 坐标（FILL_CENTER）。 */
    private fun mapToView(bounding: Rect): RectF {
        if (frameWidth <= 0 || frameHeight <= 0 || overlayView.width <= 0 || overlayView.height <= 0) {
            return RectF(bounding)
        }
        val viewWidth = overlayView.width.toFloat()
        val viewHeight = overlayView.height.toFloat()
        val scale = max(viewWidth / frameWidth, viewHeight / frameHeight)
        val dx = (viewWidth - frameWidth * scale) / 2f
        val dy = (viewHeight - frameHeight * scale) / 2f
        return RectF(
            bounding.left * scale + dx,
            bounding.top * scale + dy,
            bounding.right * scale + dx,
            bounding.bottom * scale + dy,
        )
    }

    // ------------------------------------------------------------------
    // 定格：拍照 → 单帧识别 → 回 JS → 关页
    // ------------------------------------------------------------------

    private fun freezeAndFinish() {
        if (capturing || reported) return
        val capture = imageCapture
        if (capture == null) {
            finishWithError("camera not ready")
            return
        }
        capturing = true
        captureButton.text = "识别中…"
        captureButton.isEnabled = false
        captureButton.alpha = 0.6f

        val dir = snapshotDir
        if (dir == null) {
            finishWithError("snapshot dir missing")
            return
        }
        val outFile = File(dir, "${ObjDetectSession.SNAPSHOT_PREFIX}${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(outFile).build()
        capture.takePicture(
            options,
            ioExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    detectStillAndReport(outFile)
                }

                override fun onError(exception: ImageCaptureException) {
                    LogUtils.e(TAG, "capture failed: ${exception.message}")
                    finishWithError("capture failed: ${exception.message ?: "unknown"}")
                }
            },
        )
    }

    private fun detectStillAndReport(file: File) {
        val detector = stillDetector
        if (detector == null) {
            finishWithError("detector not ready")
            return
        }
        ioExecutor.execute {
            try {
                // 拍出来的 jpeg 带 EXIF 方向：先旋正、覆写回同一文件，再送检测——
                // 绝对路径文件、WebView 渲染、识别坐标三者同一像素系。
                val decoded = ObjDetectSession.decodeUprightBitmap(file)
                if (decoded == null) {
                    finishWithError("snapshot decode failed")
                    return@execute
                }
                saveBitmapAsJpeg(decoded.third, file)
                val width = decoded.first
                val height = decoded.second
                val input = InputImage.fromBitmap(decoded.third, 0)
                detector.process(input)
                    .addOnSuccessListener { objects ->
                        val result = JSONObject().apply {
                            put("code", 0)
                            put("mode", "live")
                            put("snapshotPath", file.absolutePath)
                            // 跟随宿主虚拟文件前缀（dsh-go 配置 hostfile:// 时 WebViewClient
                            // 只拦该前缀；硬编码 difile:// 会让 canvas createImage 拿不到
                            // 拦截响应，表现为「图片加载失败」——真机联调 2026-12-16 实锤）。
                            put("snapshotDifile", PathUtils.pathToVirtual(file))
                            put("width", width)
                            put("height", height)
                            put("detections", ObjDetectSession.detectionsJson(objects, maxResults))
                        }
                        reported = true
                        ObjDetectSession.completeLive(result)
                        finish()
                    }
                    .addOnFailureListener { e ->
                        finishWithError("detect failed: ${e.message ?: "unknown"}")
                    }
            } catch (e: Exception) {
                LogUtils.e(TAG, "still detect failed: ${e.message}")
                finishWithError("detect failed: ${e.message ?: "unknown"}")
            }
        }
    }

    private fun saveBitmapAsJpeg(bitmap: android.graphics.Bitmap, file: File) {
        FileOutputStream(file).use { out ->
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
        }
    }

    private fun finishWithError(message: String) {
        if (reported) return
        reported = true
        ObjDetectSession.failLive(message)
        runOnUiThread { finish() }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 契约：未定格关闭也回最近一帧 jpeg + 当时检测，与 ✕ 同一条定格管线。
        freezeAndFinish()
    }

    companion object {
        private const val TAG = "ObjDetectActivity"
        const val EXTRA_MAX_RESULTS = "com.didi.dimina.extra.OBJDETECT_MAX_RESULTS"
        const val EXTRA_CLASSIFY = "com.didi.dimina.extra.OBJDETECT_CLASSIFY"
        const val EXTRA_SNAPSHOT_DIR = "com.didi.dimina.extra.OBJDETECT_SNAPSHOT_DIR"
        private const val CAPTURE_BUTTON_TEXT = "定格识别"
        private const val CLOSE_BUTTON_SIZE_DP = 44
        private const val CLOSE_BUTTON_SIDE_MARGIN_DP = 16
        private const val CLOSE_BUTTON_TOP_MARGIN_DP = 32
        private const val CAPTURE_BUTTON_HEIGHT_DP = 48
        private const val CAPTURE_BUTTON_SIDE_MARGIN_DP = 24
        private const val CAPTURE_BUTTON_BOTTOM_MARGIN_DP = 16

        fun createIntent(context: Context, maxResults: Int, classify: Boolean, snapshotDir: String): Intent {
            return Intent(context, ObjDetectActivity::class.java)
                .putExtra(EXTRA_MAX_RESULTS, maxResults)
                .putExtra(EXTRA_CLASSIFY, classify)
                .putExtra(EXTRA_SNAPSHOT_DIR, snapshotDir)
        }
    }
}

internal class BoxLabel(val text: String, val classified: Boolean)

/**
 * 逐帧分析：YUV → InputImage（带旋转）→ STREAM 检测（复用 [detector]）→
 * [uiExecutor] 回调。close imageProxy 挂在任务完成回调上，保证 ML Kit 用完
 * mediaImage 再还帧；KEEP_ONLY_LATEST 会在识别慢于帧率时自动丢帧。
 */
@OptIn(ExperimentalGetImage::class)
internal class ObjDetectAnalyzer(
    private val detector: ObjectDetector,
    private val uiExecutor: Executor,
    private val onResults: (objects: List<DetectedObject>, frameWidth: Int, frameHeight: Int) -> Unit,
) : ImageAnalysis.Analyzer {

    private var frameCount = 0
    private var fpsLogAt = 0L

    @SuppressLint("UnsafeOptInUsageError")
    override fun analyze(imageProxy: androidx.camera.core.ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }
        val rotation = imageProxy.imageInfo.rotationDegrees
        val input = InputImage.fromMediaImage(mediaImage, rotation)
        val swap = rotation == 90 || rotation == 270
        val frameWidth = if (swap) imageProxy.height else imageProxy.width
        val frameHeight = if (swap) imageProxy.width else imageProxy.height
        detector.process(input)
            .addOnSuccessListener(uiExecutor) { objects ->
                // FPS 观测（验收项）：每 5s 打一次帧率。
                frameCount++
                val now = android.os.SystemClock.elapsedRealtime()
                if (fpsLogAt > 0 && now - fpsLogAt >= 5000) {
                    android.util.Log.i(
                        "ObjDetectAnalyzer",
                        "fps≈${frameCount * 1000f / (now - fpsLogAt)} ($frameCount frames / ${now - fpsLogAt}ms)",
                    )
                    frameCount = 0
                    fpsLogAt = now
                } else if (fpsLogAt == 0L) {
                    fpsLogAt = now
                }
                onResults(objects, frameWidth, frameHeight)
            }
            .addOnFailureListener { e -> LogUtils.e("ObjDetectAnalyzer", "stream detect failed: ${e.message}") }
            .addOnCompleteListener { _ -> imageProxy.close() }
    }
}

/** overlay 的单个绘制单元：View 坐标框 + 标签文本。 */
internal class MappedBox(
    val rect: RectF,
    val label: BoxLabel,
)

/**
 * 原生 overlay：圆角描边框 + 框上方标签胶囊，颜色按检测序号循环取色，
 * 纯 View 绘制不引入 Compose。
 */
internal class ObjDetectOverlayView(context: Context) : View(context) {

    private val boxes = mutableListOf<MappedBox>()

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
    }

    private val cornerRadius = 12f * resources.displayMetrics.density

    fun submit(mapped: List<MappedBox>) {
        boxes.clear()
        boxes.addAll(mapped)
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        for ((index, box) in boxes.withIndex()) {
            val color = PALETTE[index % PALETTE.size]
            strokePaint.color = color
            canvas.drawRoundRect(box.rect, cornerRadius, cornerRadius, strokePaint)

            val text = box.label.text
            val textWidth = textPaint.measureText(text)
            val padding = 6f * density
            val pillWidth = textWidth + padding * 2
            val pillHeight = textPaint.textSize + padding * 2
            val pillLeft = (box.rect.centerX() - pillWidth / 2)
                .coerceAtLeast(padding)
                .coerceAtMost(width - pillWidth - padding)
            val pillTop = (box.rect.top - pillHeight - 4f * density).coerceAtLeast(padding)
            pillPaint.color = color
            val pillRect = RectF(pillLeft, pillTop, pillLeft + pillWidth, pillTop + pillHeight)
            canvas.drawRoundRect(pillRect, pillHeight / 2f, pillHeight / 2f, pillPaint)
            canvas.drawText(
                text,
                pillRect.centerX(),
                pillTop + pillHeight / 2f - (textPaint.descent() + textPaint.ascent()) / 2f,
                textPaint,
            )
        }
    }

    companion object {
        private val PALETTE = intArrayOf(
            0xFF4CAF50.toInt(),
            0xFFFF9800.toInt(),
            0xFF2196F3.toInt(),
            0xFFE91E63.toInt(),
            0xFF9C27B0.toInt(),
            0xFF00BCD4.toInt(),
        )
    }
}

/** ✕ 关闭按钮（照 ScanCodeActivity 的 CloseButtonView）。 */
private class CloseButtonView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2f * resources.displayMetrics.density
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val iconSize = 14f * resources.displayMetrics.density
        val centerX = width / 2f
        val centerY = height / 2f
        val half = iconSize / 2f
        canvas.drawLine(centerX - half, centerY - half, centerX + half, centerY + half, paint)
        canvas.drawLine(centerX + half, centerY - half, centerX - half, centerY + half, paint)
    }
}
