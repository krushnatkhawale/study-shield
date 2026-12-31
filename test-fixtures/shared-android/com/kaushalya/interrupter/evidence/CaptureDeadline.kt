package com.kaushalya.interrupter.evidence

/** A verified capture gets a fresh, bounded window after each system ANR dialog is dismissed. */
internal class CaptureDeadline(
    private val clock: () -> Long,
    private val windowMs: Long = 15_000,
    overallMs: Long = 120_000,
    private val maxRecoveries: Int = 5
) {
    private val overallEnd = clock() + overallMs
    private var end = minOf(clock() + windowMs, overallEnd)
    var recoveries = 0
        private set

    fun expired(): Boolean = clock() >= end || clock() >= overallEnd

    fun recover(waitUntilReady: (Long) -> Unit) {
        val remaining = overallEnd - clock()
        if (recoveries >= maxRecoveries || remaining <= 0) {
            throw AssertionError("ANR dialogs kept interrupting the verified screen capture")
        }
        recoveries++
        waitUntilReady(minOf(45_000L, remaining))
        end = minOf(clock() + windowMs, overallEnd)
    }
}
