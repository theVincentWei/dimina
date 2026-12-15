package com.didi.dimina.ui.view.nativecomponent

import android.view.View
import org.json.JSONObject

/**
 * 顶层原生组件接口：由 [com.didi.dimina.ui.view.NativeComponentHost] 创建并路由，
 * presentation 交给每页的 [NativeComponentBackend]，组件自身持有并销毁自己的 SDK View。
 *
 * 从 NativeComponentHost 的私有内部接口提升而来，让 native/camera 等独立文件组件
 * 与既有类型（video/map/cover-view…）并存于同一分发口。
 */
interface NativeComponent {
    val type: String
    val view: View
    fun update(params: JSONObject)
    fun onVisibilityChanged(visible: Boolean) = Unit
    fun release()
}
