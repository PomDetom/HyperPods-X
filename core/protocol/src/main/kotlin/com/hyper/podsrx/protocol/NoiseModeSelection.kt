package com.hyper.podsrx.protocol

/** Keeps the panel selection until the accepted AACP command settles. */
class NoiseModeSelection(val mode: Int) {
    enum class Update { WAIT, FINISH, RESEND }

    private var submitting = true
    private var interruptedByReadback = false
    private var retried = false

    fun accepted() {
        submitting = false
    }

    fun observe(confirmed: Int, pending: Int, readingBack: Boolean): Update {
        if (submitting) return Update.WAIT
        if (confirmed == mode || (pending != 0 && pending != mode)) return Update.FINISH
        if (pending == mode) return Update.WAIT
        if (readingBack) {
            interruptedByReadback = true
            return Update.WAIT
        }
        if (!interruptedByReadback || retried) return Update.FINISH
        submitting = true
        retried = true
        return Update.RESEND
    }
}
