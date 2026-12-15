package com.didi.dimina.demo

import android.app.Application
import com.didi.dimina.Dimina

class App: Application() {
    override fun onCreate() {
        super.onCreate()
        Dimina.init(this, Dimina.DiminaConfig.Builder()
            .setDebugMode(true)
            .build()
        )
        // 宿主扩展模块 dsh-objdetect：原生摄像头 + ML Kit 物体识别（SDK 内置实现，
        // demo 宿主与 dsh-Go 共用同一份；注册须在 Dimina.init 之后）。
        Dimina.getInstance().registerExtModule(
            com.didi.dimina.ext.objdetect.ObjDetectExtModule.MODULE_NAME,
            com.didi.dimina.ext.objdetect.ObjDetectExtModule(),
        )
    }
}