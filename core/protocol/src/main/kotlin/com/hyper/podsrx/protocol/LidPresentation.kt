package com.hyper.podsrx.protocol

/** The presentation for one verified lid opening. */
enum class LidPresentation {
    SILENT,
    NOTIFICATION,
    NATIVE_DIALOG,
    NATIVE_ISLAND;

    companion object {
        @JvmStatic
        fun select(enabled: Boolean, interactive: Boolean, locked: Boolean, desktop: Boolean) =
            when {
                !enabled -> SILENT
                !interactive || locked -> NOTIFICATION
                desktop -> NATIVE_DIALOG
                else -> NATIVE_ISLAND
            }
    }
}
