package com.iosmaps.rea

import io.opentelemetry.android.OpenTelemetryRum
import io.opentelemetry.api.logs.Severity

/**
 * DiagLog — app log lines, now sent by the official OpenTelemetry Android agent (IosMapsApp) instead of a hand-made
 * uploader. Each post() becomes an OTel log record; the agent batches it, buffers it on disk and retries, and the
 * box collector stores it in Loki ({service_name="iosmaps-rea"}). Public functions kept for existing callers.
 */
object DiagLog {
    @Volatile var rum: OpenTelemetryRum? = null
    // Looked up per call (the SDK caches loggers): a lazy here would cache null forever if anything logs before init.
    private val logger get() = rum?.openTelemetry?.logsBridge?.get("diaglog")

    /** Logging + frame tracing switch. */
    @JvmField var enabled = BuildConfig.DIAG

    fun post(msg: String) {
        if (!enabled) return
        if (!msg.startsWith("DBG/jank frame") && !msg.startsWith("DBG/frame")) { FrameTrace.lastEvent = msg.take(80); FrameTrace.lastEventAt = android.os.SystemClock.uptimeMillis() }
        val l = logger ?: run { android.util.Log.i("DiagLog", msg); return }
        l.logRecordBuilder().setSeverity(Severity.INFO).setBody(msg.take(2000)).emit()
    }

    /** Purpose: bridge renderer logs and sampled map witnesses into this existing auto-uploaded OTel logger.
     * Invocation: unchanged MainActivity.onCreate init call, after the diagnostics switch is loaded.
     * Contract: renderer callers own their threads/sampling; each call emits a fresh SDK record. This logger owns enablement, batching and export.
     * Verification: source wiring and Java/Kotlin SAM signature review; collector receipt is runtime acceptance. */
    fun init(c: android.content.Context) {
        com.iosmaps.renderer.demo.NativeMapHost.setMarkerDiagnostics { post(it) }
    }
    fun spill() {}
    fun pending(): List<String> = emptyList()
    fun sendNow(body: String) { post(body) }
}
