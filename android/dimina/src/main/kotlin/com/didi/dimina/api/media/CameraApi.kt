package com.didi.dimina.api.media

import com.didi.dimina.api.APIResult
import com.didi.dimina.api.AsyncResult
import com.didi.dimina.api.BaseApiHandler
import com.didi.dimina.api.NoneResult
import com.didi.dimina.common.ApiUtils
import com.didi.dimina.ui.container.DiminaActivity
import org.json.JSONObject

/**
 * CameraContext API（fe `packages/service/src/api/core/camera`）：
 *   takePhoto { quality?: high|normal|low } → { tempImagePath, width, height }
 *   zoom     { zoom }                        → { zoom, maxZoom }
 *
 * 与既有 native camera 组件联动：按 apiBridgeContext 找到调用页
 * [com.didi.dimina.ui.view.NativeComponentHost]，cameraId 缺省取该页第一个
 * camera 组件（对齐微信 CameraContext 绑定页面 camera 的语义，并兼容小程序
 * 侧不带 cameraId 的既有调用）。相机权限在组件 mount 时已走 scope.camera
 * 运行时申请，这里不再二次拦截。
 */
class CameraApi : BaseApiHandler() {

    override val apiNames = setOf(TAKE_PHOTO, ZOOM)

    override fun handleAction(
        activity: DiminaActivity,
        appId: String,
        apiName: String,
        params: JSONObject,
        responseCallback: (String) -> Unit,
    ): APIResult {
        val dispatched = activity.handleCameraApiAction(apiName, params) { result ->
            result.fold(
                onSuccess = { data ->
                    val payload = data.put("errMsg", "$apiName:ok")
                    ApiUtils.invokeSuccess(params, payload, responseCallback)
                    ApiUtils.invokeComplete(params, responseCallback, payload)
                },
                onFailure = { error ->
                    val payload = JSONObject().apply {
                        put("errMsg", "$apiName:fail ${error.message ?: "unknown"}")
                    }
                    ApiUtils.invokeFail(params, payload, responseCallback)
                    ApiUtils.invokeComplete(params, responseCallback, payload)
                },
            )
        }
        if (!dispatched) {
            // 页面 host 尚未就绪（极端时序）：同步 fail，complete 由框架派发。
            return AsyncResult(
                JSONObject().apply { put("errMsg", "$apiName:fail no active mini program page") },
            )
        }
        return NoneResult()
    }

    companion object {
        const val TAKE_PHOTO = "takePhoto"
        const val ZOOM = "zoom"
    }
}
