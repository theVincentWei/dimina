package com.didi.dimina.core

import android.os.Handler
import android.os.Looper
import com.didi.dimina.common.JavaScriptUtils
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import com.didi.dimina.Dimina
import com.didi.dimina.bean.BridgeOptions
import com.didi.dimina.bean.MergedPageConfig
import com.didi.dimina.bean.PathInfo
import com.didi.dimina.common.LogUtils
import com.didi.dimina.common.PathUtils
import com.didi.dimina.common.Utils
import com.didi.dimina.common.VersionUtils
import com.didi.dimina.engine.qjs.JSValue
import com.didi.dimina.ui.view.DiminaNativeComponentBridge
import com.didi.dimina.ui.container.DiminaActivity
import com.didi.dimina.ui.view.DiminaRenderBridge
import com.didi.dimina.ui.view.GameTouchNativeRelay
import com.didi.dimina.ui.view.GameTouchRelaySwitch
import com.didi.dimina.ui.view.MiniProgramWebView
import com.didi.dimina.ui.view.postMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 拆掉一个页面运行时状态的两种原因。微信里 unloadPage 只有路由事件（reLaunch/
 * redirectTo/navigateBack/switchTab）会触发，退出小程序走的是 onAppEnterBackground，
 * 只派发 App.onHide，页面不收 onUnload。
 */
enum class PageStateTeardown {
    /** 路由卸载页面：页面确实被路由销毁。 */
    ROUTING,

    /** 退出小程序或整体换运行时：运行时随后整体销毁，页面不派发 onUnload。 */
    EXIT,
}

/**
 * Author: Doslin
 */
class Bridge(
    val options: BridgeOptions,
    var parent: DiminaActivity,
) {
    private val tag = "Bridge"
    private val id: String = "bridge_${Utils.uuid()}"

    /** 对外只读的桥 id（[game-touch] 原生触摸快路等容器内组件以此键控消息）。 */
    val bridgeId: String get() = id

    // [game-touch] BEGIN 原生触摸快路开关（微维测/AB 期，整块可删）：
    // 启动（建桥）时读一次文件，触摸路径上零文件 IO。关闭=不设委托、不注入能力标志。
    internal val nativeGameTouchEnabled: Boolean =
        GameTouchRelaySwitch.isEnabledFor(options.runtimeType, parent.filesDir, options.appId)

    /** 挂在本桥 webview 上的快路委托，activity 在 createBridge 后设置；销毁时摘除。 */
    internal var gameTouchRelay: GameTouchNativeRelay? = null
    // [game-touch] END

    @Volatile
    private var serviceResource: Boolean = false
    @Volatile
    private var renderResource: Boolean = false
    @Volatile
    private var resourceLoadedForwarded: Boolean = false
    @Volatile
    private var destroyed: Boolean = false
    @Volatile
    private var resourceLoadId: String? = null
    private val canvasChannel = CanvasBinaryChannel(options.webview) { ready -> options.jscore.setCanvasBinaryReady(id, ready) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pageVisibilityLedger = PageVisibilityLedger { delivery ->
        options.jscore.postMessage(
            if (delivery == PageVisibilityDelivery.SHOW) "pageShow" else "pageHide",
            mapOf("bridgeId" to id)
        )
    }

    // [rperf] BEGIN 原生三段打点初始化（微维测期，整块可删）
    init {
        RperfNativeStats.attach(parent.filesDir)
    }
    // [rperf] END

    /**
     * Bridge 初始化逻辑
     */
    // 保存回调引用以便在销毁时移除
    private val serviceInvokeHandler: (JSONObject) -> JSValue? = { msg -> messageInvoke("service", msg) }
    private val servicePublishHandler: (JSONObject) -> Unit = { msg -> messagePublish(msg) }
    private val canvasPublishHandler: (JSONObject, Long, (String?) -> Unit) -> Unit = { msg, deadline, done -> messagePublish(msg, deadline, done) }

    fun init(addHandler: Boolean = true) {
        if (addHandler) {
            options.jscore.invoke(id, serviceInvokeHandler)
            options.jscore.publish(id, servicePublishHandler)
            options.jscore.canvasPublish(id, canvasPublishHandler)

            // Add JavaScript interface for DiminaRenderBridge
            options.webview.addJavascriptInterface(
                DiminaRenderBridge(
                    invokeHandler = { msg -> messageInvoke("render", msg) },
                    publishHandler = { msg -> messagePublish(msg) }
                ), DiminaRenderBridge.TAG)
            options.webview.addJavascriptInterface(
                DiminaNativeComponentBridge(
                    touchHandler = { msg -> parent.dispatchNativeComponentTouch(msg, this@Bridge) }
                ), DiminaNativeComponentBridge.TAG)
        }
        // 加载模版页面。调试模式通过 URL 参数让 pageFrame 在 render 初始化前启用 vConsole。
        val vConsoleQuery = if (Dimina.getInstance().isDebugMode()) "?vconsole=1" else ""
        options.webview.loadUrl(
            "${PathUtils.WEBVIEW_JSSDK_BASE_URL}${VersionUtils.getJSVersion()}/main/pageFrame.html$vConsoleQuery"
        )
    }

    /**
     * Start the bridge by loading resources in both render thread and logic thread.
     */
    fun start(visible: Boolean? = null) {
        val currentResourceLoadId = synchronized(this) {
            destroyed = false
            resourceLoadId = Utils.uuid()
            pageVisibilityLedger.onStart(visible)
            resourceLoadId!!
        }

        // [game-touch] 能力标志注入：start 由 pageLoaded 门控，此时 pageFrame 文档已就绪。
        // fe render 的 createGameCanvas 据此跳过 DOM touch/mouse 监听（原生快路接管）。
        // 开关关闭时不注入 → render 照常注册 DOM 监听，行为与旧版完全一致（A/B 基线臂）。
        if (nativeGameTouchEnabled) {
            options.webview.evaluateJavascript("window.__diminaNativeGameTouch=true", null)
        }

        // [perf-flush] 二进制通道就绪探测提前到页面就绪时。原实现 probe() 只在 canvasNodeSync
        // 回退分支顺带触发——游戏容器通常没有 sync canvas 查询，通道可能整场不可就绪，
        // 每帧 canvasNodeFlush 只能走 WebView 文本通道（postMessage ~9-10ms/帧）。
        // 每 2s 重试至就绪；probe() 幂等（ready/probing 双闸，页未就绪的尝试自动放开闸）。
        val eagerProbe = object : Runnable {
            override fun run() {
                if (destroyed) return
                canvasChannel.probe()
                if (!canvasBinaryReady()) {
                    mainHandler.postDelayed(this, 2000)
                }
            }
        }
        mainHandler.postDelayed(eagerProbe, 500)

        // 通知渲染线程加载资源
        options.webview.postMessage(
            "loadResource",
            mapOf(
                "bridgeId" to id,
                "resourceLoadId" to currentResourceLoadId,
                "appId" to options.appId,
                "runtimeType" to options.runtimeType,
                "debugEnabled" to Dimina.getInstance().isDebugMode().toString(),
                "pagePath" to options.pathInfo.pagePath,
                "root" to options.root,
                "baseUrl" to PathUtils.WEBVIEW_JSAPP_BASE_URL
            )
        )

        // 使用协程在后台线程执行耗时的JS操作
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val jsFilePath = File(
                    parent.filesDir,
                    "jsapp/${options.appId}/${options.root}/logic.js"
                ).absolutePath

                // evaluateFromFile 会自动处理重复加载的问题
                options.jscore.evaluateFromFile(jsFilePath)

                // 发送 loadResource 消息
                options.jscore.postMessage(
                    "loadResource",
                    JSONObject().apply {
                        put("bridgeId", id)
                        put("resourceLoadId", currentResourceLoadId)
                        put("appId", options.appId)
                        put("runtimeType", options.runtimeType)
                        put("pagePath", options.pathInfo.pagePath)
                        put("query", options.pathInfo.query ?: JSONObject())
                        put("scene", options.scene)
                        put("root", options.root)
                        put("baseUrl", PathUtils.WEBVIEW_JSAPP_BASE_URL)
                        options.referrerInfo?.let {
                            put("referrerInfo", JSONObject(it.toString()))
                        }
                    }
                )

                LogUtils.d(tag, "Bridge started and resources loaded in background thread")
            } catch (e: Exception) {
                LogUtils.e(tag, "Error starting bridge: ${e.message}")
            }
        }
    }

    /**
     * 消息处理
     */
    // Only the service thread waits; WebView work and its callback run on the UI thread.
    private fun canvasNodeSync(body: JSONObject): JSValue {
        fun failure(reason: String) = JSValue.createObject(JSONObject().put("error", reason).toString())
        if (Looper.myLooper() == Looper.getMainLooper()) return failure("Canvas query requires the service thread")
        val latch = CountDownLatch(1)
        val result = AtomicReference<JSONObject>()
        val active = AtomicBoolean(true)
        val deadline = System.currentTimeMillis() + 4500
        @Suppress("UNCHECKED_CAST")
        val buffers = body.remove("__diminaCanvasBuffers") as? Array<ByteArray> ?: emptyArray()
        val request = body
        val call = JavaScriptUtils.invokeWithJson("__diminaCanvasSync", request.toString())
        Handler(Looper.getMainLooper()).post {
            if (!active.get()) return@post
            if (destroyed) {
                result.set(JSONObject().put("error", "Canvas page has been disposed"))
                latch.countDown()
            } else {
                canvasChannel.error?.let { error ->
                    result.set(JSONObject().put("error", error)); latch.countDown(); return@post
                }
                if (buffers.isNotEmpty() || canvasBinaryReady()) {
                    canvasChannel.query(body, buffers, deadline) { value, error ->
                        result.set(runCatching { JSONObject(value ?: "{}") }.getOrElse { JSONObject() }.apply {
                            if (error != null) put("error", error)
                        })
                        latch.countDown()
                    }
                    return@post
                }
                options.webview.evaluateJavascript("(function(){try{return $call}catch(e){return {error:String(e)}}})()") { value ->
                    result.set(runCatching { JSONObject(value) }.getOrElse {
                        JSONObject().put("error", "Canvas renderer returned no result")
                    })
                    canvasChannel.probe()
                    latch.countDown()
                }
            }
        }
        val completed = try { latch.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) {
            active.set(false)
            Thread.currentThread().interrupt()
            return failure("Canvas query interrupted")
        }
        active.set(false)
        if (!completed) return failure("Canvas query timed out")
        return JSValue.createObject(result.get().toString())
    }

    private fun canvasBinaryReady(): Boolean = options.jscore.isCanvasBinaryReady(id)

    private fun messageInvoke(source: String, msg: JSONObject): JSValue? {
        if (destroyed) {
            return null
        }

        val body = msg.getJSONObject("body")
        val bridgeId = body.optString("bridgeId")

        // render→container 保留 bridgeId 校验（渲染层可能残留旧桥消息）。
        // service→container 不校验：service 是单例上下文，为当前栈顶页面服务，其
        // API 消息携带的 id 来自 fe service 路由器（redirectTo 换桥后与桥 id 不同源，
        // 真机实证 2026-11-11：双拼教练结果页所有 API invoke 被此处静默丢弃导致
        // 按钮/跳转全失效），且下游 transMsg 一律以本桥 id 重新键控，放行安全。
        if (source != "service" && bridgeId.isNotEmpty() && bridgeId != id) {
            LogUtils.d(tag, "[Container] DROP msg from $source (bridgeId mismatch): msg=$bridgeId mine=$id type=${msg.optString("type")}")
            return JSValue.createUndefined()
        }
        val incomingResourceLoadId = body.optString("resourceLoadId")
        if (incomingResourceLoadId.isNotEmpty() && incomingResourceLoadId != resourceLoadId) {
            LogUtils.d(tag, "[Container] DROP msg from $source (resourceLoadId mismatch): msg=$incomingResourceLoadId mine=$resourceLoadId type=${msg.optString("type")}")
            return JSValue.createUndefined()
        }

        val type = msg.getString("type")
        val target = msg.getString("target")

        if (source == "service" && target == "container" && type == "canvasNodeSync") {
            return canvasNodeSync(body)
        }

        LogUtils.d(tag, "[Container] receive msg from $source: $type")

        // Create transMsg object
        val transMsg = JSONObject().apply {
            put("type", type)
            put("body", JSONObject().apply {
                put("bridgeId", id)
                put("pagePath", options.pathInfo.pagePath)
                put("scene", options.scene)
                put("query", options.pathInfo.query)
                options.referrerInfo?.let {
                    put("referrerInfo", JSONObject(it.toString()))
                }
                // Copy all properties from original body
                for (key in body.keys()) {
                    put(key, body.get(key))
                }
            })
        }

        when (target) {
            "service" -> {
                when (type) {
                    "serviceResourceLoaded" -> {
                        val resourceLoaded = markResourceLoaded(service = true)
                        options.jscore.notifyServiceReady()
                        if (resourceLoaded) {
                            transMsg.put("type", "resourceLoaded")
                        } else {
                            return null
                        }
                    }

                    "renderResourceLoaded" -> {
                        if (markResourceLoaded(service = false)) {
                            transMsg.put("type", "resourceLoaded")
                        } else {
                            return null
                        }
                    }

                    "renderResourceLoadFailed" -> {
                        synchronized(this) {
                            renderResource = false
                            resourceLoadedForwarded = false
                        }
                    }
                }
                forwardToService(transMsg)
            }

            "container" -> {
                if (type == "invokeAPI") {
                    // 调用容器侧 API
                    return handleApiInvocation(body)
                } else if (type == "domReady") {
                    // 隐藏 Loading
                    parent.onDomReady()
                }
            }

            "webview" -> {
                if (type == "invokeAPI") {
                    return handleApiInvocation(body)
                }
            }
        }
        return null
    }

    fun handleEmbeddedWebViewMessage(message: JSONObject) {
        val normalizedMessage = JSONObject(message.toString())
        val body = normalizedMessage.optJSONObject("body") ?: return
        body.put("bridgeId", id)
        if (body.has("parentWebViewId")) {
            body.put("parentWebViewId", id)
        }
        messageInvoke("webview", normalizedMessage)
    }

    /**
     * 消息中转
     */
    private fun messagePublish(msg: JSONObject, deadline: Long = Long.MAX_VALUE, admitted: ((String?) -> Unit)? = null) {
        // [rperf] BEGIN 原生三段打点（微维测期，整块可删）：帧级 probe 走本线程 ThreadLocal，
        // handler_ms = 本函数进入→返回。ENABLED=false 时所有调用为 null 空操作。
        val rperfProbe = RperfNativeStats.open()
        try {
        // [rperf] END
            if (destroyed) {
                admitted?.invoke("Canvas page has been disposed")
                return
            }
            val body = msg.getJSONObject("body")
            val bridgeId = body.optString("bridgeId")
            if (bridgeId.isNotEmpty() && bridgeId != id) {
                admitted?.invoke("Canvas page does not match")
                return
            }

            val target = msg.getString("target")
            // [rperf] 只对 target==render 且 body.name==canvasNodeFlush 出样本（整块可删）
            RperfNativeStats.markFlush(rperfProbe, target, body)
            if (admitted != null && target != "render") { admitted("Invalid Canvas publication target"); return }
            if (target == "service") {
                //  转发到逻辑线程
                options.jscore.postMessage(msg.toString())
            } else if (target == "render") {
                @Suppress("UNCHECKED_CAST")
                val buffers = body.remove("__diminaCanvasBuffers") as? Array<ByteArray> ?: emptyArray()
                if (deadline <= System.currentTimeMillis()) { admitted?.invoke("Canvas publication timed out"); return }
                canvasChannel.error?.let { admitted?.invoke(it); return }
                if (canvasBinaryReady()) {
                    // [rperf] 包一层准入回调：记录「handler 返回后才准入」的帧数（整块可删）
                    val rperfAdmitted: ((String?) -> Unit)? = if (RperfNativeStats.eligible(rperfProbe)) {
                        { error -> RperfNativeStats.notifyAdmitted(rperfProbe); admitted?.invoke(error) }
                    } else {
                        admitted
                    }
                    canvasChannel.publish(msg, buffers, deadline, rperfAdmitted)
                    return
                }
                if (buffers.isNotEmpty()) { admitted?.invoke("Canvas binary page is unavailable"); return }
                // 转发到渲染线程
                // [rperf] BEGIN 非二进制通道回退路径：msg.toString() 即 b 段（整块可删）
                val rperfJsonStartNs = if (RperfNativeStats.eligible(rperfProbe)) System.nanoTime() else 0L
                val rperfText = msg.toString()
                if (rperfJsonStartNs != 0L) {
                    RperfNativeStats.addJson(rperfProbe, System.nanoTime() - rperfJsonStartNs)
                    RperfNativeStats.markFallback(rperfProbe)
                }
                options.webview.postMessage(rperfText)
                // [rperf] END
                admitted?.invoke(null)
            }
        // [rperf] BEGIN 出样本（整块可删）
        } finally {
            RperfNativeStats.finish(rperfProbe)
        }
        // [rperf] END
    }

    private fun isResourceLoaded(): Boolean {
        return serviceResource && renderResource
    }

    @Synchronized
    private fun markResourceLoaded(service: Boolean): Boolean {
        if (destroyed) {
            return false
        }
        if (service) {
            serviceResource = true
        } else {
            renderResource = true
        }
        if (!isResourceLoaded() || resourceLoadedForwarded) {
            return false
        }
        resourceLoadedForwarded = true
        return true
    }

    @Synchronized
    private fun forwardToService(msg: JSONObject) {
        if (destroyed) {
            return
        }
        options.jscore.postMessage(msg.toString())
        if (msg.optString("type") == "resourceLoaded") {
            pageVisibilityLedger.onResourceReady()
        }
    }

    fun pageShow() {
        pageVisibilityLedger.onShow()
    }

    fun pageHide() {
        pageVisibilityLedger.onHide()
    }

    fun destroy(
        keepHandler: Boolean = false,
        reason: PageStateTeardown = PageStateTeardown.ROUTING,
    ) {
        parent.clearNativeComponents(this)
        // [game-touch] BEGIN 桥销毁即摘快路：丢挂起 move + 拒后续事件（防旧桥幽灵触摸）。
        // 只摘自己挂的委托——旧 WebView 被新桥复用时不清掉新桥刚挂的快路（整块可删）。
        gameTouchRelay?.let { relay ->
            relay.dispose()
            (options.webview as? MiniProgramWebView)?.clearGameTouchDelegate(relay)
            gameTouchRelay = null
        }
        // [game-touch] END
        val wasResourceLoaded = isResourceLoaded()
        synchronized(this) {
            destroyed = true
            canvasChannel.close()
            serviceResource = false
            renderResource = false
            resourceLoadedForwarded = false
            resourceLoadId = null
            pageVisibilityLedger.reset()
        }

        // 发送页面卸载消息。退出小程序不是路由，页面不该收 onUnload——运行时紧接着整体销毁。
        if (wasResourceLoaded && reason == PageStateTeardown.ROUTING) {
            options.jscore.postMessage("pageUnload", mapOf("bridgeId" to id))
        }

        if (!keepHandler) {
            // 移除在 init() 中添加的回调
            options.jscore.removeInvoke(id, serviceInvokeHandler)
            options.jscore.removePublish(id, servicePublishHandler)
            options.jscore.removeCanvasPublish(id, canvasPublishHandler)
        }

        LogUtils.d(tag, "Bridge destroyed and callbacks removed")
    }

    /**
     * Handles API invocation from JavaScript
     */
    private fun handleApiInvocation(body: JSONObject): JSValue? {
        try {
            val apiName = body.getString("name")

            // Handle params that could be either a JSONObject or a string
            val params = when {
                // Case 1: params is already a JSONObject
                body.optJSONObject("params") != null -> body.getJSONObject("params")

                // Case 2: params is a string, try to parse it as JSON
                body.has("params") -> {
                    val paramsValue = body.opt("params")
                    if (paramsValue is JSONArray) {
                        JSONObject().apply { put("args", body.optJSONArray("params"))}
                    } else {
                        JSONObject().apply { put("args", body.optString("params"))}
                    }
                }

                // Case 3: params is missing or null
                else -> JSONObject()
            }

            LogUtils.d(tag, "API invocation: $apiName")

            // Use MiniApp to handle API invocation
            return parent.runWithBridgeContext(this) {
                MiniApp.getInstance().invokeAPI(
                    appId = options.appId,
                    context = parent,
                    apiName = apiName,
                    params = params,
                    structuredResponseCallback = { response -> options.jscore.postMessage(response) }
                ) { response ->
                    // Send response back to JavaScript
                    options.jscore.postMessage(response)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            LogUtils.e(tag, "Error invoking API: ${e.message}")
            return null
        }
    }

    /**
     * 更新 Bridge 的配置信息
     * @param pathInfo 新的路径信息
     * @param root 新的根路径
     * @param configInfo 新的页面配置
     */
    fun updateOptions(
        pathInfo: PathInfo,
        root: String,
        configInfo: MergedPageConfig
    ) {


        // 更新 options 中的相关配置
        options.pathInfo = pathInfo
        options.root = root
        options.configInfo = configInfo

        LogUtils.d(tag, "Bridge options updated: pathInfo=$pathInfo, root=$root")
    }
}
