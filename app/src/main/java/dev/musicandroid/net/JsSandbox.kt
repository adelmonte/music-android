package dev.musicandroid.net

import android.content.Context
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptSandbox
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The JavaScript engine for YouTube's player challenges: Android's
 * JavaScriptSandbox (V8, in WebView's own process), so a solver that runs
 * out of stack or memory fails one solve instead of taking the app down.
 */
class JsSandbox(context: Context) {
    private val context = context.applicationContext
    private var sandbox: JavaScriptSandbox? = null

    @Synchronized private fun connect(): JavaScriptSandbox {
        sandbox?.let { return it }
        if (!JavaScriptSandbox.isSupported()) throw IOException("this phone's WebView has no JavaScript sandbox")
        val s = JavaScriptSandbox.createConnectedInstanceAsync(context).get(30, TimeUnit.SECONDS)
        // The player script is megabytes: more than one binder transaction carries.
        if (!s.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) {
            s.close()
            throw IOException("this phone's WebView is too old for YouTube's player script")
        }
        sandbox = s
        return s
    }

    fun run(script: String): String {
        val s = connect()
        val params = IsolateStartupParameters()
        if (s.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE)) params.maxHeapSizeBytes = 512L shl 20
        params.maxEvaluationReturnSizeBytes = 64 shl 20
        val isolate = try {
            s.createIsolate(params)
        } catch (e: Exception) {
            // The sandbox process died: connect again next time.
            synchronized(this) { if (sandbox === s) { runCatching { s.close() }; sandbox = null } }
            throw IOException("JavaScript sandbox: ${e.message}", e)
        }
        try {
            return isolate.evaluateJavaScriptAsync(script).get(120, TimeUnit.SECONDS)
        } catch (e: Exception) {
            throw IOException("JavaScript: ${(e.cause ?: e).message}", e)
        } finally {
            runCatching { isolate.close() }
        }
    }

    companion object {
        /** Point [InnerTube] at this engine, the solver scripts in assets, and a cache folder. */
        fun install(context: Context) {
            if (InnerTube.engine != null) return
            val app = context.applicationContext
            val sandbox = JsSandbox(app)
            InnerTube.cacheDir = java.io.File(app.cacheDir, "yt-innertube")
            InnerTube.scripts = {
                val read = { name: String -> app.assets.open("ejs/$name").bufferedReader().use { it.readText() } }
                read("yt.solver.lib.min.js") to read("yt.solver.core.js")
            }
            InnerTube.engine = sandbox::run
        }
    }
}
