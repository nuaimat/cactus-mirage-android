package com.nuaimat.cactus_mirage_live

/** JNI wrapper around libcactus (Cactus Compute engine 4.2.2, Apache-2.0).
 *  The engine holds exactly one vision model per process and is not thread-safe:
 *  every describe() call must come from the single analysis thread. */
class CactusEngine {
    external fun setThreads(threads: Int): Int
    external fun load(cact: ByteArray): Int
    external fun modelsLoaded(): Int
    external fun lastError(): String
    external fun describe(
        rgb: ByteArray, width: Int, height: Int,
        options: String, language: String
    ): String?

    companion object {
        init { System.loadLibrary("cactusbridge") }
    }
}
