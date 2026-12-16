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
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.google.mlkit.vision.objects.custom.CustomObjectDetectorOptions
import com.google.mlkit.vision.objects.ObjectDetectorOptionsBase
import com.google.mlkit.common.model.LocalModel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 宿主扩展模块 `dsh-objdetect`：原生摄像头 + ML Kit 物体识别（打包在 SDK 内，
 * 宿主一行 `Dimina.getInstance().registerExtModule(ObjDetectExtModule.MODULE_NAME,
 * ObjDetectExtModule())` 即启用，demo 宿主与 dsh-Go 同一份实现）。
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
 * 检测标签：ML Kit 预置粗分类五类（时尚商品 / 食物 / 居家商品 / 地点 / 植物），
 * `label` 给模型原文、`labelZh` 按归一化文本查表给中文（index 语义在 bundled
 * 17.0.2 上与文档类目序不符，已废弃，QA 2026-12-15 实锤）；无分类结果时标
 * 「物体#trackingId」。STREAM_MODE 至多 5 个物体（ML Kit bundled 上限）。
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
        val detector: ObjectDetector,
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
            val analyzer = ObjDetectAnalyzer(detector, mainExecutor()) { objects, frameWidth, frameHeight ->
                onAttachFrame(cameraId, objects, frameWidth, frameHeight)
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
    /** attach 会话新的一帧检测结果（主线程回调），按契约输出检测帧像素坐标进持续流。 */
    private fun onAttachFrame(
        cameraId: String,
        objects: List<DetectedObject>,
        frameWidth: Int,
        frameHeight: Int,
    ) {
        val attached = attachedCameras[cameraId] ?: return
        val normalized = JSONArray()
        for ((index, obj) in objects.take(attached.maxResults).withIndex()) {
            // 契约：流帧 box 一律像素系（检测帧像素坐标），与 photo/live success 回执一致，
            // 小程序端 boxmap.js 按「检测帧像素 → cover 映射到显示区」换算。
            normalized.put(detectedObjectJson(obj, ordinal = index + 1, box = null))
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
                    val input = InputImage.fromBitmap(bitmap, 0)
                    detector.process(input)
                        .addOnSuccessListener { objects ->
                            val result = JSONObject().apply {
                                put("code", 0)
                                put("mode", "photo")
                                put("width", imageWidth)
                                put("height", imageHeight)
                                put("detections", detectionsJson(objects, maxResults))
                            }
                            main.post { callback.onSuccess(result) }
                        }
                        .addOnFailureListener { e ->
                            main.post {
                                callback.onFail(errMsg("dshObjDetect:fail ${e.message ?: "detect failed"}"))
                            }
                        }
                        .addOnCompleteListener {
                            detector.close()
                            bitmap.recycle()
                        }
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

    /** SSD MobileNet v1 1.0 quant（COCO 80 类，DetectionPostProcess 4 输出，ML Kit 标准示例模型）。
     *  来源：storage.googleapis.com/download.tensorflow.org/models/tflite/coco_ssd_mobilenet_v1_1.0_quant_2018_06_29.zip
     *  4,183,312 B；标签 91 行含 ??? 空槽首行，cocoCnMap 全覆盖。 */
    internal const val MODEL_ASSET_PATH = "detect.tflite"

    /**
     * COCO 80 类自定义模型开关：当前关。实测两个候选模型均与 ML Kit
     * CustomObjectDetector 不兼容（要求 TF Model Maker 导出的 DetectionPostProcess
     * 4 输出格式）：
     * a) EfficientDet-Lite0 int8（HF litert-community，4,602,795 B）——MediaPipe 格式
     *    2 输出，初始化报「expected 4 outputs, found 2」
     * b) SSD MobileNet v1 quant 2018（4,183,312 B，TF 官方托管）——TOCO 转换输出
     *    3D，初始化报「got 3D, expected 4D」
     * 拿到 Model Maker 导出格式模型后置 true 启用。识别功能当前走 bundled 5 粗类。
     */
    internal const val USE_CUSTOM_MODEL = false

    internal fun buildDetector(
        context: android.content.Context,
        streaming: Boolean,
        classify: Boolean,
        maxResults: Int = 10,
        scoreThreshold: Float = 0.5f,
    ): ObjectDetector {
        // 双模型回退（调研报告 §二.6 预列策略）：
        // 1) 首选 EfficientDet-Lite0 int8 自定义模型（COCO 80 类细标签）——要求
        //    Model Maker/DetectionPostProcess 4 输出格式；HF litert-community 的
        //    MediaPipe 格式模型（2 输出）ML Kit/Task 均拒绝初始化（真机实锤
        //    「expected exactly 4 outputs, found 2」进程级 crash），失败自动回退。
        // 2) 回退 ML Kit 预置模型（5 粗类，STREAM_MODE 自带 tracking）。
        //    label 中文映射双表查询：cocoCnMap（自定义标签）未命中回退 zhByText。
        fun buildCustom(): ObjectDetector {
            val mode = if (streaming) {
                ObjectDetectorOptionsBase.STREAM_MODE
            } else {
                ObjectDetectorOptionsBase.SINGLE_IMAGE_MODE
            }
            val localModel = LocalModel.Builder().setAssetFilePath(MODEL_ASSET_PATH).build()
            val builder = CustomObjectDetectorOptions.Builder(localModel)
                .setDetectorMode(mode)
                .enableMultipleObjects()
            if (classify) {
                builder.enableClassification()
                builder.setClassificationConfidenceThreshold(0.5f)
                builder.setMaxPerObjectLabelCount(1)
            }
            return ObjectDetection.getClient(builder.build())
        }
        fun buildBundled(): ObjectDetector {
            val builder = ObjectDetectorOptions.Builder()
                .setDetectorMode(if (streaming) ObjectDetectorOptionsBase.STREAM_MODE else ObjectDetectorOptionsBase.SINGLE_IMAGE_MODE)
            if (classify) builder.enableClassification()
            builder.enableMultipleObjects()
            return ObjectDetection.getClient(builder.build())
        }
        return if (USE_CUSTOM_MODEL) {
            try {
                buildCustom()
            } catch (e: Exception) {
                LogUtils.e(TAG, "custom model init failed, falling back to bundled model: ${e.message}")
                buildBundled()
            }
        } else {
            buildBundled()
        }
    }

    /** DetectedObject 列表 → 契约 detections 数组（像素/归一化坐标由调用方决定）。 */
    internal fun detectionsJson(objects: List<DetectedObject>, maxResults: Int): JSONArray {
        val array = JSONArray()
        for ((index, obj) in objects.take(maxResults).withIndex()) {
            array.put(detectedObjectJson(obj, ordinal = index + 1, box = null))
        }
        return array
    }

    /**
     * 单个检测对象 → 契约 JSON。[box] 传 null 时取图像像素坐标（photo/定格照），
     * 传 (frameWidth, frameHeight) 时输出 0-1 归一化（持续流）。
     */
    internal fun detectedObjectJson(obj: DetectedObject, ordinal: Int, box: Pair<Int, Int>?): JSONObject {
        val bounding = obj.boundingBox
        val label = obj.labels.maxByOrNull { it.confidence }
        val trackingId = obj.trackingId
        val normalized = box != null
        val frameWidth = box?.first ?: 1
        val frameHeight = box?.second ?: 1
        fun coordinate(value: Int, frame: Int): Double =
            if (normalized) (value.toDouble() / frame).coerceIn(0.0, 1.0) else value.toDouble()
        return JSONObject().apply {
            put("id", trackingId ?: ordinal)
            if (label != null) {
                put("label", label.text)
                val zh = zhLabelOf(label)
                put("labelZh", zh)
                put("labelCn", zh)
                put("score", label.confidence.toDouble())
            } else {
                put("label", "object")
                val fallback = trackingId?.let { "物体#$it" } ?: "物体"
                put("labelZh", fallback)
                put("labelCn", fallback)
                put("score", 1.0)
            }
            put(
                "box",
                JSONArray(
                    listOf(
                        coordinate(bounding.left, frameWidth),
                        coordinate(bounding.top, frameHeight),
                        coordinate(bounding.right, frameWidth),
                        coordinate(bounding.bottom, frameHeight),
                    ),
                ),
            )
        }
    }

    /**
     * 中文映射：COCO 90 槽中英对照（基准：EfficientDet-Lite0 内嵌 labelmap.txt 90 行，
     * HF litert-community 镜像逐行核对）。`???` 为模型空槽位，映射「未知」；
     * 未命中键回退英文原文；STREAM_MODE 首帧可能空标签，detectedObjectJson 有回退兜底。
     */
    internal fun zhLabelOf(label: DetectedObject.Label): String {
        val key = label.text.trim().lowercase()
        if (key.isEmpty() || key == "???") return "未知"
        return cocoCnMap[key] ?: label.text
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
