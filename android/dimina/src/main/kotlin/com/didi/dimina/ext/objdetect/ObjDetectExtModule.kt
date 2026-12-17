package com.didi.dimina.ext.objdetect

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.exifinterface.media.ExifInterface
import com.didi.dimina.api.ext.ExtCallback
import com.didi.dimina.api.ext.ExtModuleHandler
import com.didi.dimina.common.LogUtils
import com.didi.dimina.common.PathUtils
import com.didi.dimina.ui.container.DiminaActivity
import com.didi.dimina.ui.view.nativecomponent.NativeCameraComponent
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.google.mlkit.vision.objects.ObjectDetectorOptionsBase
import com.google.android.odml.image.MediaMlImageBuilder
import com.google.android.odml.image.MlImage
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.task.vision.detector.ObjectDetector as TaskObjectDetector
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 宿主扩展模块 `dsh-objdetect`：原生摄像头 + 物体识别（打包在 SDK 内，
 * 宿主一行 `Dimina.getInstance().registerExtModule(ObjDetectExtModule.MODULE_NAME,
 * ObjDetectExtModule())` 即启用，demo 宿主与 dsh-Go 同一份实现）。
 *
 * 推理引擎：主路 TFLite Task Library + EfficientDet-Lite0 int8（COCO 80 类细标签，
 * Model Maker DetectionPostProcess 4 输出格式，ML Kit 只吃 SSD V1 4D boxes 拒收该
 * 格式）；Task 初始化失败自动回退 bundled ML Kit 预置模型（5 粗类 + STREAM_MODE
 * tracking）。两套 API 输出经 [ObjDetectResult] 桥接为同一中间表示，契约输出同形。
 *
 * wire 契约（service 侧 `wx.extBridge` / `wx.extOnBridge`）：
 *   一次性 `event='dshObjDetect'`，data `{mode:'live'|'photo'|'attach'|'detach',
 *   maxResults?=10, classify?=true}`：
 *     - photo：data 另带 `imagePath`（`difile://` 临时路径或调用方沙盒内绝对路径，
 *       只读调用方小程序自己的存储，防沙盒逃逸）→ 无 UI 单帧识别 → success
 *       `{code:0, mode:'photo', width, height, detections:[{id,label,labelZh,score,
 *       box:[x0,y0,x1,y1](图像像素坐标)}]}`。
 *     - live：申请相机运行时权限（拒绝回 `{code:-1,
 *       errMsg:'dshObjDetect:fail camera permission denied'}`）→ 原生全屏竖屏
 *       CameraX 预览 + ML Kit STREAM 检测 + 原生 overlay 框/标签；〔定格识别〕/
 *       ✕ / 系统返回都走「拍定格照 → 单帧识别 → success
 *       `{code:0, mode:'live', snapshotPath(绝对路径), snapshotDifile(difile://
 *       可渲染路径, 附加字段), width, height, detections(box=定格照像素坐标)}`
 *       → 自动关页」。
 *     - attach：data 另带 `cameraId`（页面 `<camera>` 组件 id）→ 不开 Activity，
 *       直接把 ML Kit STREAM 分析器挂到该组件的常驻 ImageAnalysis 上 → success
 *       `{code:0, mode:'attach', cameraId, maxResults, classify}`，此后经
 *       dshObjDetectStream 持续推帧；camera 组件销毁/页面退出自动解绑。
 *     - detach：data `{mode:'detach', cameraId}` → 解绑检测器（幂等）→ success
 *       `{code:0, mode:'detach', cameraId}`。
 *   持续订阅 `event='dshObjDetectStream'`：live 页/attach 会话期间按 500ms 节流推
 *   `{detections:[{...box 为检测帧像素坐标 [x0,y0,x1,y1], 与 success 回执同像素系}],
 *   width, height, ts}`；
 *   extOffBridge 或小程序销毁由框架触发退订（[ApiRegistry] 清理），live 页关闭
 *   即源头停流。
 *
 * 检测标签：主路 COCO 80 类细标签（EfficientDet-Lite0 内嵌 90 行 labelmap），
 * `label` 给模型原文（如 cup）、`labelZh`/`labelCn` 按归一化文本查 cocoCnMap 给
 * 中文（??? 空槽映射「未知」）；bundled 回退分支为 ML Kit 预置粗分类五类（时尚
 * 商品 / 食物 / 居家商品 / 地点 / 植物，STREAM_MODE 至多 5 个物体），查表未命中
 * 回退英文原文；无分类结果时标「物体」或「物体#trackingId」（仅 bundled 有
 * trackingId）。
 *
 * 状态归属：一次性回执与 live 页引用全部挂在 [ObjDetectSession]（进程内单例，
 * 与宿主注册了几个模块实例无关，同一时刻至多一个 live 页）。
 */
class ObjDetectExtModule : ExtModuleHandler {

    override fun handle(event: String, data: JSONObject, callback: ExtCallback): Runnable? {
        return when (event) {
            EVENT_DETECT -> {
                ObjDetectSession.handleDetect(data, callback)
                null
            }
            EVENT_STREAM -> ObjDetectSession.registerStreamSink(callback)
            else -> {
                callback.onFail(ObjDetectSession.errMsg("dshObjDetect:fail unknown event \"$event\""))
                null
            }
        }
    }

    companion object {
        /** 与小程序侧 `wx.extBridge` 的 `module` 参数一致。 */
        const val MODULE_NAME = "dsh-objdetect"

        /** 一次性识别事件名（即 wire 契约里的 action 名）。 */
        const val EVENT_DETECT = "dshObjDetect"

        /** 持续流订阅事件名。 */
        const val EVENT_STREAM = "dshObjDetectStream"
    }
}

/**
 * dshObjDetect 的进程内会话表：live 页单例 + 流订阅表 + photo 线程池。
 * 所有状态只在主线程读写（[main] 队列），photo 解码跑在 [io]。
 */
internal object ObjDetectSession {

    private const val TAG = "ObjDetectExt"

    const val DEFAULT_MAX_RESULTS = 10
    const val MAX_RESULTS_HARD_CAP = 50

    /** 持续流节流周期（契约默认值；extOnBridge 不带参数，固定 500ms）。 */
    const val STREAM_THROTTLE_MS = 500L

    /** 定格照/末帧 jpeg 的文件名前缀（落在调用方小程序沙盒 temp 根下）。 */
    const val SNAPSHOT_PREFIX = "objdetect_"

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    /** 一次性 live 调用的回执；页定格/关闭/失败时点用一次后置空。 */
    private var liveCallback: ExtCallback? = null

    @Volatile
    private var livePage: ObjDetectActivity? = null

    /** attach 模式的挂载表（cameraId → 会话）。只在主线程读写。 */
    private val attachedCameras = mutableMapOf<String, AttachedCamera>()

    private class AttachedCamera(
        val detector: ObjDetector,
        val component: NativeCameraComponent,
        val maxResults: Int,
    )

    private val streamSinks = LinkedHashSet<ExtCallback>()
    private var lastStreamAt = 0L

    // ------------------------------------------------------------------
    // 一次性调用入口
    // ------------------------------------------------------------------

    fun handleDetect(data: JSONObject, callback: ExtCallback) {
        val mode = data.optString("mode", "")
        val maxResults = data.optInt("maxResults", DEFAULT_MAX_RESULTS)
            .coerceIn(1, MAX_RESULTS_HARD_CAP)
        val classify = data.optBoolean("classify", true)
        when (mode) {
            "photo" -> detectPhoto(data.optString("imagePath", ""), maxResults, classify, callback)
            "live" -> startLive(maxResults, classify, callback)
            "attach" -> attachToCamera(data.optString("cameraId", ""), maxResults, classify, callback)
            "detach" -> detachFromCamera(data.optString("cameraId", ""), callback)
            else -> callback.onFail(errMsg("dshObjDetect:fail mode must be \"live\" or \"photo\" or \"attach\" or \"detach\""))
        }
    }

    // ------------------------------------------------------------------
    // attach：绑定页面 <camera> 组件的常驻 ImageAnalysis（不开 Activity）
    // ------------------------------------------------------------------

    private fun attachToCamera(cameraId: String, maxResults: Int, classify: Boolean, callback: ExtCallback) {
        main.post {
            if (cameraId.isEmpty()) {
                callback.onFail(errMsg("dshObjDetect:fail cameraId required"))
                return@post
            }
            // 同 cameraId 重复 attach 幂等替换：先解绑旧会话再挂新的。
            detachCameraLocked(cameraId)
            val activity = DiminaActivity.foregroundActivityForExtModule()
            if (activity == null) {
                callback.onFail(errMsg("dshObjDetect:fail no foreground mini program activity"))
                return@post
            }
            val component = activity.findAttachedCameraComponent(cameraId)
            if (component == null) {
                callback.onFail(errMsg("dshObjDetect:fail camera \"$cameraId\" not found on current page"))
                return@post
            }
            val detector = buildDetector(activity, streaming = true, classify = classify, maxResults = maxResults)
            val analyzer = ObjDetectAnalyzer(detector, mainExecutor()) { results, frameWidth, frameHeight ->
                onAttachFrame(cameraId, results, frameWidth, frameHeight)
            }
            if (!component.attachStreamAnalyzer(analyzer)) {
                detector.close()
                callback.onFail(errMsg("dshObjDetect:fail camera \"$cameraId\" is not running (permission denied or preview stopped)"))
                return@post
            }
            attachedCameras[cameraId] = AttachedCamera(detector, component, maxResults)
            component.onReleased = { onCameraComponentReleased(cameraId) }
            callback.onSuccess(
                JSONObject()
                    .put("code", 0)
                    .put("mode", "attach")
                    .put("cameraId", cameraId)
                    .put("maxResults", maxResults)
                    .put("classify", classify),
            )
        }
    }

    private fun detachFromCamera(cameraId: String, callback: ExtCallback) {
        main.post {
            detachCameraLocked(cameraId)
            callback.onSuccess(
                JSONObject()
                    .put("code", 0)
                    .put("mode", "detach")
                    .put("cameraId", cameraId),
            )
        }
    }

    /** 主线程：解绑并释放 cameraId 的检测会话（幂等，无会话则空操作）。 */
    private fun detachCameraLocked(cameraId: String) {
        val removed = attachedCameras.remove(cameraId) ?: return
        removed.component.detachStreamAnalyzer()
        removed.component.onReleased = null
        try {
            removed.detector.close()
        } catch (e: Exception) {
            LogUtils.e(TAG, "close attach detector failed: ${e.message}")
        }
    }

    /** camera 组件销毁（页面退出/tab 卸载）时由组件 release 回调，自动解绑。 */
    fun onCameraComponentReleased(cameraId: String) {
        main.post { detachCameraLocked(cameraId) }
    }

    /** attach 会话新的一帧检测结果（主线程回调），按契约输出检测帧像素坐标进持续流。 */
    private fun onAttachFrame(
        cameraId: String,
        results: List<ObjDetectResult>,
        frameWidth: Int,
        frameHeight: Int,
    ) {
        val attached = attachedCameras[cameraId] ?: return
        val normalized = JSONArray()
        for ((index, result) in results.take(attached.maxResults).withIndex()) {
            // 契约：流帧 box 一律像素系（检测帧像素坐标），与 photo/live success 回执一致，
            // 小程序端 boxmap.js 按「检测帧像素 → cover 映射到显示区」换算。
            // Task Library 无内置 tracking——id 用帧内序号（wx:key 用 idx，非硬需求）；
            // bundled 回退分支仍有 ML Kit trackingId，detectedObjectJson 优先用它。
            normalized.put(detectedObjectJson(result, ordinal = index + 1, box = null))
        }
        publishStreamFrame(normalized, frameWidth, frameHeight)
    }

    /** objdetect 主线程执行器（供 analyzer 回调跳回主线程）。 */
    internal fun mainExecutor(): java.util.concurrent.Executor =
        java.util.concurrent.Executor { command -> main.post(command) }

    // ------------------------------------------------------------------
    // live：原生全屏识别页
    // ------------------------------------------------------------------

    private fun startLive(maxResults: Int, classify: Boolean, callback: ExtCallback) {
        main.post {
            val current = livePage
            if (current != null && !current.isFinishing && !current.isDestroyed) {
                callback.onFail(errMsg("dshObjDetect:fail live session busy"))
                return@post
            }
            val activity = DiminaActivity.foregroundActivityForExtModule()
            if (activity == null) {
                callback.onFail(errMsg("dshObjDetect:fail no foreground mini program activity"))
                return@post
            }
            // 定格照必须落在调用方小程序的沙盒 temp 根（WebView 的 difile:// 拦截
            // 只放行 temp/user 两个根），appId 要在页面盖上去之前解析好。
            val appId = activity.getMiniProgram().appId
            val snapshotDir = try {
                PathUtils.appTempRoot(activity.applicationContext, appId)
            } catch (e: Exception) {
                null
            }
            if (snapshotDir == null) {
                callback.onFail(errMsg("dshObjDetect:fail cannot resolve mini program sandbox"))
                return@post
            }
            liveCallback = callback
            val intent = ObjDetectActivity.createIntent(
                activity,
                maxResults = maxResults,
                classify = classify,
                snapshotDir = snapshotDir.absolutePath,
            )
            activity.startActivity(intent)
        }
    }

    fun onLivePageStarted(page: ObjDetectActivity) {
        livePage = page
    }

    fun onLivePageDestroyed(page: ObjDetectActivity) {
        if (livePage === page) livePage = null
    }

    fun completeLive(result: JSONObject) {
        main.post {
            val callback = liveCallback
            liveCallback = null
            callback?.onSuccess(result)
        }
    }

    fun failLive(message: String) {
        main.post {
            val callback = liveCallback
            liveCallback = null
            callback?.onFail(errMsg("dshObjDetect:fail $message"))
        }
    }

    // ------------------------------------------------------------------
    // 持续流（extOnBridge keep 通道）
    // ------------------------------------------------------------------

    fun registerStreamSink(callback: ExtCallback): Runnable {
        main.post { streamSinks.add(callback) }
        return Runnable {
            main.post { streamSinks.remove(callback) }
        }
    }

    /**
     * 新的一帧检测结果（box 为检测帧像素坐标）；按 500ms 节流推给全部订阅者。
     * payload 带 width/height（分析帧 upright 尺寸），小程序按 cover 映射画框。
     */
    fun publishStreamFrame(detections: JSONArray, width: Int, height: Int) {
        if (streamSinks.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastStreamAt < STREAM_THROTTLE_MS) return
        lastStreamAt = now
        val payload = JSONObject().apply {
            put("detections", detections)
            put("width", width)
            put("height", height)
            put("ts", System.currentTimeMillis())
        }
        // 流帧探针（联调/验收）：500ms 节流下 ~2 条/s，logcat 直接对 JSON 核对
        // label/labelCn 细标签与 box 像素系。直走 android.util.Log（release 包
        // debuggable=false 时 LogUtils 静默，fps 探针同姿势）。
        android.util.Log.i(TAG, "stream frame: $payload")
        for (sink in streamSinks.toList()) {
            try {
                sink.onSuccess(payload)
            } catch (e: Exception) {
                LogUtils.e(TAG, "publish stream failed: ${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------
    // photo：无 UI 单帧识别
    // ------------------------------------------------------------------

    private fun detectPhoto(imagePath: String, maxResults: Int, classify: Boolean, callback: ExtCallback) {
        main.post {
            if (imagePath.isEmpty()) {
                callback.onFail(errMsg("dshObjDetect:fail imagePath required"))
                return@post
            }
            val activity = DiminaActivity.foregroundActivityForExtModule()
            if (activity == null) {
                callback.onFail(errMsg("dshObjDetect:fail no foreground mini program activity"))
                return@post
            }
            val appId = activity.getMiniProgram().appId
            val appContext = activity.applicationContext
            io.execute {
                try {
                    // 只放行调用方沙盒（包根/user/temp）：difile:// 与绝对路径都收，
                    // 绝对路径越界直接 fail，防沙盒逃逸。
                    val realPath = PathUtils.pathToReal(appContext, imagePath, appId)
                    val file = File(realPath)
                    if (!file.isFile) {
                        failOnMain(callback, "image not found")
                        return@execute
                    }
                    val decoded = decodeUprightBitmap(file)
                        ?: run {
                            failOnMain(callback, "image decode failed")
                            return@execute
                        }
                    val detector = buildDetector(activity, streaming = false, classify = classify, maxResults = maxResults)
                    val imageWidth = decoded.first
                    val imageHeight = decoded.second
                    val bitmap = decoded.third
                    // detect 同步调用（Task Library 与 bundled await 都是阻塞式），
                    // 已在 io 线程执行；先关回执再释放资源。
                    val results = detector.detect(bitmap)
                    val result = JSONObject().apply {
                        put("code", 0)
                        put("mode", "photo")
                        put("width", imageWidth)
                        put("height", imageHeight)
                        put("detections", detectionsJson(results, maxResults))
                    }
                    main.post { callback.onSuccess(result) }
                    detector.close()
                    bitmap.recycle()
                } catch (e: Exception) {
                    // pathToReal 抛出 = 路径越界；其余为读文件失败。
                    LogUtils.e(TAG, "photo detect failed: ${e.message}")
                    failOnMain(callback, e.message ?: "image unreadable")
                }
            }
        }
    }

    private fun failOnMain(callback: ExtCallback, message: String) {
        main.post { callback.onFail(errMsg("dshObjDetect:fail $message")) }
    }

    /**
     * EXIF 感知的竖直解码：先按 EXIF 方向旋正再缩放上限 2048px（ML Kit 输入上限
     * 保护），返回 (width, bitmap)。识别坐标全部基于返回的 bitmap 像素系。
     */
    internal fun decodeUprightBitmap(file: File): Triple<Int, Int, Bitmap>? {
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
        val width = if (exifDegrees == 90 || exifDegrees == 270) bitmap.height else bitmap.width
        val height = if (exifDegrees == 90 || exifDegrees == 270) bitmap.width else bitmap.height
        return Triple(width, height, bitmap)
    }

    private fun readExifDegrees(file: File): Int {
        return try {
            when (ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )) {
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

    // ------------------------------------------------------------------
    // 检测器与结果整形（live 页也走这里，保持两路输出同形）
    // ------------------------------------------------------------------

    /** EfficientDet-Lite0 int8（COCO 80 类细标签，Model Maker DetectionPostProcess 4 输出）。
     *  来源：Kaggle TensorFlow 官方发布（kaggle.com/models/tensorflow/efficientdet，lite0 int8）
     *  + tflite-support MetadataWriter 注入 TFLITE_METADATA（COCO 90 槽 labelmap.txt，
     *  mean=0/std=255）。Task Library 0.4.4 硬性要求模型带 metadata，Kaggle 原生变体
     *  不带（真机实锤「require TFLite Model Metadata」→ 回退 bundled），注入后 4,563,075 B，
     *  SHA256 8c87f7291db2dfcd663a3ebc7b92c609b55b2be13736d280221b4468353cb4fa。 */
    internal const val MODEL_ASSET_PATH = "efficientdet_lite0_int8.tflite"

    /** EfficientDet labelmap 的空槽占位文本（COCO 90 槽里 @11 与 81–89）；命中即丢弃该检测。 */
    internal const val LABELMAP_EMPTY_SLOT = "???"

    /**
     * COCO 80 类自定义模型开关：已开。EfficientDet-Lite0 int8（Kaggle 官方 + 注入
     * metadata）为 Model Maker DetectionPostProcess 4 输出格式，标签 90 槽内嵌
     * metadata（labels 与 cocoCnMap 同序，??? @11 + 81-89 空槽）。Task Library 是
     * 它的正确推理 API（ML Kit 只吃 SSD V1 风格 [1,1,N,4] 4D boxes，真机 androidTest
     * 实锤两次格式被拒后定位）。false 时直接走 bundled ML Kit（5 粗类），供回退
     * 路径复验。
     */
    internal const val USE_CUSTOM_MODEL = true

    /**
     * 检测器装配（双模型回退，photo/attach/live 四条链路共用）：
     * 1) USE_CUSTOM_MODEL=true 时首选 TFLite Task Library + EfficientDet-Lite0 int8
     *    （COCO 80 类细标签）；初始化失败（含 native lib 加载的 UnsatisfiedLinkError
     *    这类 Error，故 catch Throwable）自动回退 bundled ML Kit 预置模型（5 粗类 +
     *    STREAM_MODE tracking），契约输出经 [ObjDetectResult] 桥接保持同形。
     * 2) USE_CUSTOM_MODEL=false 直接走 bundled——回退路径复验用此开关。
     * 两路 detect 均为同步阻塞调用，节流/丢帧策略由调用方（分析线程 +
     * KEEP_ONLY_LATEST）控制；classify 参数只对 bundled 生效（ML Kit 分类是可选
     * 开关），Task Library 路径模型自带分类，无可关项。
     */
    internal fun buildDetector(
        context: android.content.Context,
        streaming: Boolean,
        classify: Boolean,
        maxResults: Int = 10,
        scoreThreshold: Float = 0.5f,
    ): ObjDetector {
        if (USE_CUSTOM_MODEL) {
            try {
                val options = TaskObjectDetector.ObjectDetectorOptions.builder()
                    .setMaxResults(maxResults)
                    .setScoreThreshold(scoreThreshold)
                    .setNumThreads(4)
                    .build()
                return TaskLibDetector(
                    TaskObjectDetector.createFromFileAndOptions(context, MODEL_ASSET_PATH, options),
                    streaming = streaming,
                    bundledFactory = { MlKitDetector(buildBundledDetector(streaming, classify)) },
                )
            } catch (e: Throwable) {
                LogUtils.e(TAG, "custom model init failed, falling back to bundled model: ${e.message}")
            }
        }
        return MlKitDetector(buildBundledDetector(streaming, classify))
    }

    /** bundled ML Kit 预置模型（5 粗类）构建——回退分支专用，逻辑与切换前一致。 */
    private fun buildBundledDetector(streaming: Boolean, classify: Boolean): ObjectDetector {
        val builder = ObjectDetectorOptions.Builder()
            .setDetectorMode(
                if (streaming) ObjectDetectorOptionsBase.STREAM_MODE else ObjectDetectorOptionsBase.SINGLE_IMAGE_MODE,
            )
        if (classify) builder.enableClassification()
        builder.enableMultipleObjects()
        return ObjectDetection.getClient(builder.build())
    }

    /** 检测结果列表 → 契约 detections 数组（像素/归一化坐标由调用方决定）。 */
    internal fun detectionsJson(results: List<ObjDetectResult>, maxResults: Int): JSONArray {
        val array = JSONArray()
        for ((index, result) in results.take(maxResults).withIndex()) {
            array.put(detectedObjectJson(result, ordinal = index + 1, box = null))
        }
        return array
    }

    /**
     * 单个检测对象 → 契约 JSON。[box] 传 null 时取图像像素坐标（photo/定格照），
     * 传 (frameWidth, frameHeight) 时输出 0-1 归一化（持续流）。
     * id：bundled 回退分支用 ML Kit 稳定 trackingId，Task 路径降级为帧内序号
     * （Task Library 无内置 tracking，小程序 wx:key 用 idx，非硬需求）。
     */
    internal fun detectedObjectJson(result: ObjDetectResult, ordinal: Int, box: Pair<Int, Int>?): JSONObject {
        val normalized = box != null
        val frameWidth = box?.first ?: 1
        val frameHeight = box?.second ?: 1
        fun coordinate(value: Float, frame: Int): Double =
            if (normalized) (value.toDouble() / frame).coerceIn(0.0, 1.0) else value.toDouble()
        return JSONObject().apply {
            put("id", result.trackingId ?: ordinal)
            if (result.label.isNotEmpty()) {
                put("label", result.label)
                val zh = zhLabelOf(result.label)
                put("labelZh", zh)
                put("labelCn", zh)
                put("score", result.score.toDouble())
            } else {
                put("label", "object")
                val fallback = result.trackingId?.let { "物体#$it" } ?: "物体"
                put("labelZh", fallback)
                put("labelCn", fallback)
                put("score", 1.0)
            }
            put(
                "box",
                JSONArray(
                    listOf(
                        coordinate(result.box.left, frameWidth),
                        coordinate(result.box.top, frameHeight),
                        coordinate(result.box.right, frameWidth),
                        coordinate(result.box.bottom, frameHeight),
                    ),
                ),
            )
        }
    }

    /**
     * 中文映射：COCO 90 槽中英对照（基准：EfficientDet-Lite0 内嵌 labelmap.txt 90 行，
     * HF litert-community 镜像逐行核对）。`???` 为模型空槽位——Task 路径已在
     * [fromTaskDetection] 丢弃，这里仍防御性映射「未知」；
     * 未命中键回退英文原文；STREAM_MODE 首帧可能空标签，detectedObjectJson 有回退兜底。
     */
    internal fun zhLabelOf(labelText: String): String {
        val key = labelText.trim().lowercase()
        if (key.isEmpty() || key == "???") return "未知"
        return cocoCnMap[key] ?: labelText
    }

    private val cocoCnMap: Map<String, String> = mapOf(
        "person" to "人",
        "bicycle" to "自行车",
        "car" to "汽车",
        "motorcycle" to "摩托车",
        "airplane" to "飞机",
        "bus" to "公交车",
        "train" to "火车",
        "truck" to "卡车",
        "boat" to "船",
        "traffic light" to "红绿灯",
        "fire hydrant" to "消防栓",
        "???" to "未知",
        "stop sign" to "停车标志",
        "parking meter" to "停车计时器",
        "bench" to "长椅",
        "bird" to "鸟",
        "cat" to "猫",
        "dog" to "狗",
        "horse" to "马",
        "sheep" to "绵羊",
        "cow" to "牛",
        "elephant" to "大象",
        "bear" to "熊",
        "zebra" to "斑马",
        "giraffe" to "长颈鹿",
        "backpack" to "背包",
        "umbrella" to "雨伞",
        "handbag" to "手提包",
        "tie" to "领带",
        "suitcase" to "行李箱",
        "frisbee" to "飞盘",
        "skis" to "滑雪板",
        "snowboard" to "滑雪单板",
        "sports ball" to "球类",
        "kite" to "风筝",
        "baseball bat" to "棒球棒",
        "baseball glove" to "棒球手套",
        "skateboard" to "滑板",
        "surfboard" to "冲浪板",
        "tennis racket" to "网球拍",
        "bottle" to "瓶子",
        "wine glass" to "高脚杯",
        "cup" to "杯子",
        "fork" to "叉子",
        "knife" to "刀",
        "spoon" to "勺子",
        "bowl" to "碗",
        "banana" to "香蕉",
        "apple" to "苹果",
        "sandwich" to "三明治",
        "orange" to "橙子",
        "broccoli" to "西兰花",
        "carrot" to "胡萝卜",
        "hot dog" to "热狗",
        "pizza" to "披萨",
        "donut" to "甜甜圈",
        "cake" to "蛋糕",
        "chair" to "椅子",
        "couch" to "沙发",
        "potted plant" to "盆栽",
        "bed" to "床",
        "dining table" to "餐桌",
        "toilet" to "马桶",
        "tv" to "电视",
        "laptop" to "笔记本电脑",
        "mouse" to "鼠标",
        "remote" to "遥控器",
        "keyboard" to "键盘",
        "cell phone" to "手机",
        "microwave" to "微波炉",
        "oven" to "烤箱",
        "toaster" to "烤面包机",
        "sink" to "水槽",
        "refrigerator" to "冰箱",
        "book" to "书本",
        "clock" to "时钟",
        "vase" to "花瓶",
        "scissors" to "剪刀",
        "teddy bear" to "泰迪熊",
        "hair drier" to "吹风机",
        "toothbrush" to "牙刷",
    )

    internal fun errMsg(message: String): JSONObject = JSONObject().apply { put("errMsg", message) }
}

/**
 * 两套推理 API（Task Library Detection / ML Kit DetectedObject）桥接的统一中间表示：
 * 契约整形（detectedObjectJson）、overlay 绘制（live 页）只写一份，回退分支不残废。
 * label 空串表示无分类结果（bundled 未开分类），整形层回退「物体/#id」兜底。
 */
internal class ObjDetectResult(
    /** 图像像素系框（Task RectF / ML Kit Int Rect 已统一到 Float）。 */
    val box: android.graphics.RectF,
    /** 最高分标签原文；COCO 80 类细标签（Task）或 bundled 5 粗类（回退）。 */
    val label: String,
    val score: Float,
    /** ML Kit STREAM_MODE 的稳定追踪 id；Task Library 无内置 tracking → null。 */
    val trackingId: Int?,
)

/** 检测器抽象：Task Library 主路与 bundled ML Kit 回退共用，detect 均为同步阻塞调用。 */
internal interface ObjDetector : AutoCloseable {
    /** photo/定格照：ARGB Bitmap 单帧识别。 */
    fun detect(bitmap: Bitmap): List<ObjDetectResult>

    /** 相机流：YUV_420_888 media.Image + sensor rotation（CameraX ImageAnalysis 帧）。 */
    fun detect(image: android.media.Image, rotationDegrees: Int): List<ObjDetectResult>
}

/** Task Library 主路实现（EfficientDet-Lite0 int8，COCO 80 类细标签）。
 *  detect 内部 catch Throwable：Task 路运行期任何异常（含 NoClassDefFoundError 这类
 *  Error，2026-12-16 真机 R8 裁类 FATAL 实锤——分析线程异常绝不能冒泡杀宿主进程）
 *  自动降级：流式（attach/live）转 [bundledFactory] 建的 bundled ML Kit STREAM 代理
 *  （真机 STREAM 路径实锤可靠）；单帧（photo/still）直接返回空列表 fail-safe——
 *  bundled ML Kit SINGLE_IMAGE_MODE 单帧在公开 libtensorflowlite_jni.so 共存的
 *  APK 里 native SIGSEGV（2026-12-17 真机实锤，SIGSEGV 无法 Java-catch，不可
 *  作为降级目标），0 检出优于进程崩溃。 */
internal class TaskLibDetector(
    private val detector: TaskObjectDetector,
    private val streaming: Boolean,
    private val bundledFactory: () -> ObjDetector,
) : ObjDetector {

    /** 流式运行期降级代理（懒建，建失败为 null → 返回空列表丢帧）。 */
    @Volatile
    private var fallback: ObjDetector? = null

    private fun detectWithFallback(
        singleFrame: Boolean,
        taskCall: () -> List<ObjDetectResult>,
        fallbackCall: (ObjDetector) -> List<ObjDetectResult>,
    ): List<ObjDetectResult> {
        return try {
            taskCall()
        } catch (t: Throwable) {
            android.util.Log.e(
                "ObjDetectExt",
                "task detect failed: ${t.javaClass.simpleName} ${t.message}",
            )
            // 单帧 fail-safe：bundled 单帧有 native SIGSEGV 风险（见类注释），不降级。
            if (singleFrame) return emptyList()
            val fb = synchronized(this) {
                fallback ?: runCatching { bundledFactory() }.getOrNull()?.also { fallback = it }
            }
            try {
                if (fb != null) fallbackCall(fb) else emptyList()
            } catch (t2: Throwable) {
                LogUtils.e("ObjDetectExt", "bundled fallback detect failed: ${t2.message}")
                emptyList()
            }
        }
    }

    override fun detect(bitmap: Bitmap): List<ObjDetectResult> = detectWithFallback(
        singleFrame = true,
        taskCall = { detector.detect(TensorImage.fromBitmap(bitmap)).mapNotNull(::fromTaskDetection) },
        fallbackCall = { fb -> fb.detect(bitmap) },
    )

    override fun detect(image: android.media.Image, rotationDegrees: Int): List<ObjDetectResult> =
        detectWithFallback(
            singleFrame = false,
            taskCall = {
                // YUV_420_888 相机帧走 Task Library 官方 MlImage 通路（odml 内部完成
                // YUV→RGB 与 rotation；输入 320×320 由 Task 库自动 resize）。close 只
                // 释放 wrapper，media.Image 生命周期仍归调用方 ImageProxy（检测完成
                // 后再还帧）。
                val mlImage: MlImage = MediaMlImageBuilder(image).setRotation(rotationDegrees).build()
                try {
                    detector.detect(mlImage).mapNotNull(::fromTaskDetection)
                } finally {
                    mlImage.close()
                }
            },
            fallbackCall = { fb -> fb.detect(image, rotationDegrees) },
        )

    override fun close() {
        try {
            detector.close()
        } finally {
            fallback?.close()
        }
    }
}

/** bundled ML Kit 回退实现（5 粗类 + STREAM_MODE tracking），逻辑与切换前一致。
 *  ⚠️ 单帧路径（SINGLE_IMAGE_MODE photo/still）在公开 libtensorflowlite_jni.so
 *  共存的 release APK 里有 native SIGSEGV（2026-12-17 真机实锤，ML Kit 内部管线
 *  与公开 TF so 的加载冲突嫌疑）——attach 流式路径实锤可靠；单帧由调用方
 *  fail-safe 处理（TaskLibDetector 单帧降级不进此路径）。 */
internal class MlKitDetector(private val detector: ObjectDetector) : ObjDetector {

    override fun detect(bitmap: Bitmap): List<ObjDetectResult> =
        // ML Kit process 是异步 Task 风格 API，await 同步桥接（已在 io/分析线程）。
        Tasks.await(detector.process(InputImage.fromBitmap(bitmap, 0))).map(::fromMlKitObject)

    override fun detect(image: android.media.Image, rotationDegrees: Int): List<ObjDetectResult> =
        Tasks.await(detector.process(InputImage.fromMediaImage(image, rotationDegrees))).map(::fromMlKitObject)

    override fun close() = detector.close()
}

/**
 * Task Library Detection → 统一中间表示。labelmap 空槽（`???`）或无标签的检测直接丢弃
 * （返回 null，调用方 mapNotNull）。真机实锤（2026-12-17）：Lite0 会在背景/低特征区域给
 * 空槽类别打出 52% 这类过阈值的分，之前被 zhLabelOf 映射成「未知」输出成稳定的假阳性框
 * （「未知 52%，label=???」）——空槽不是类别，不能当检测结果输出。score 阈值本身已是 0.5
 * （[buildDetector] 默认），问题不在阈值而在空槽标签没被过滤。
 */
private fun fromTaskDetection(detection: org.tensorflow.lite.task.vision.detector.Detection): ObjDetectResult? {
    val category = detection.categories.maxByOrNull { it.score } ?: return null
    val label = category.label.trim()
    if (label.isEmpty() || label == ObjDetectSession.LABELMAP_EMPTY_SLOT) return null
    return ObjDetectResult(
        box = detection.boundingBox,
        label = label,
        score = category.score,
        trackingId = null,
    )
}

/** ML Kit DetectedObject → 统一中间表示（保留 trackingId 语义）。 */
private fun fromMlKitObject(obj: DetectedObject): ObjDetectResult {
    val label = obj.labels.maxByOrNull { it.confidence }
    return ObjDetectResult(
        box = android.graphics.RectF(obj.boundingBox),
        label = label?.text ?: "",
        score = label?.confidence ?: 1f,
        trackingId = obj.trackingId,
    )
}
