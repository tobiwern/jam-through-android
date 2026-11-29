package com.jamthrough

object NativeEngine {
    init {
        System.loadLibrary("jamthrough")
    }

    /** Returns 0 on success, otherwise an Oboe result code. Device id 0 means the system default. */
    @JvmStatic external fun nativeStart(inputDeviceId: Int, outputDeviceId: Int): Int
    @JvmStatic external fun nativeStop()
    @JvmStatic external fun nativeSetInputGain(gain: Float)
    @JvmStatic external fun nativeIsRunning(): Boolean
    @JvmStatic external fun nativeHasFailed(): Boolean
    @JvmStatic external fun nativeInfo(): String
}
