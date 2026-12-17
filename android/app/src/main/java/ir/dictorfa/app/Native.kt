package ir.dictorfa.app

/** Bridge to the Rust tinyasr engine. Every call returns "OK:<text>" or "ERR:<message>". */
object Native {
    init { System.loadLibrary("dictor_android") }

    interface Progress { fun onProgress(percent: Int) }

    @JvmStatic external fun loadModels(asrGz: String, vadGz: String, threads: Int): String
    @JvmStatic external fun transcribeFile(path: String, lang: String, srt: Boolean, lowCpu: Boolean, cb: Progress): String
    @JvmStatic external fun cancelFile()
    @JvmStatic external fun liveStart(lang: String, lowCpu: Boolean): String
    @JvmStatic external fun livePush(pcm: FloatArray, len: Int): String
    @JvmStatic external fun liveFinish(): String
    @JvmStatic external fun liveCancel()
}

/** Splits a native reply into (ok, payload). */
fun String.native(): Pair<Boolean, String> =
    if (startsWith("OK:")) true to substring(3) else false to removePrefix("ERR:")
