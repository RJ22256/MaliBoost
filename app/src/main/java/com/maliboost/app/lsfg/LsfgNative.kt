package com.maliboost.app.lsfg

/** JNI surface of libmaliboost_lsfg.so (see app/src/main/cpp/lsfg_bridge.cpp). */
object LsfgNative {
    /** False when the APK was built without the lsfg-vk-android sources. */
    val loaded: Boolean = runCatching { System.loadLibrary("maliboost_lsfg") }.isSuccess

    external fun importDll(dllPath: String, outDir: String): String
    external fun probe(): String
    external fun init(shaderDir: String, flowScale: Float, generationCount: Int, performance: Boolean)
    external fun createContext(w: Int, h: Int, outputs: Int): IntArray
    external fun present()
    external fun destroy()
}
