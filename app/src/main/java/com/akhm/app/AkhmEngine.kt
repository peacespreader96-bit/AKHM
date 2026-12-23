package com.akhm.app

interface TokenCallback {
    fun onTokenUtf8(bytes: ByteArray)
}

object AkhmEngine {
    init {
        System.loadLibrary("akhm")
    }

    external fun nativeLoad(
        modelPath: String,
        nCtx: Int = 4096,
        nThreads: Int = 4,
        temp: Float = 0.1f,
        topK: Int = 50,
        repeatPenalty: Float = 1.1f
    ): Boolean

    external fun nativeGenerate(
        prompt: String,
        maxTokens: Int = 512,
        callback: TokenCallback
    ): Float

    external fun nativeStop()
    external fun nativeUnload()
}
