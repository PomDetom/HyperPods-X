package com.hyper.podsrx.device

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import androidx.core.app.NotificationCompat
import com.hyper.podsrx.DeviceSettingsActivity
import com.hyper.podsrx.R
import com.hyper.podsrx.hook.HubBundles
import com.hyper.podsrx.hook.HubWire
import com.hyper.podsrx.i18n.stringResolver
import com.hyper.podsrx.i18n.text

internal enum class PopupReason(val labelRes: Int) {
    LID_OPEN(R.string.case_opened),
    CONNECTED(R.string.earbuds_connected),
    PREVIEW(R.string.popup_preview),
    ISLAND_PREVIEW(R.string.island_preview),
}

/**
 * Coordinates the app-side fallback notifications and preview requests; the native popup and island
 * belong to the Bluetooth host's hub, and [native] asks it for one.
 */
class PopupController(private val context: Context, private val native: (preview: Boolean, island: Boolean, onResult: (Boolean) -> Unit) -> Unit) {
    private val strings = context.stringResolver()
    private val handler = Handler(Looper.getMainLooper())
    private var lastAutomatic = Long.MIN_VALUE / 2
    private var generation = 0L

    internal fun show(reason: PopupReason, preview: Boolean = false) {
        handler.post {
            val now = android.os.SystemClock.elapsedRealtime()
            if (!preview && now - lastAutomatic < 10_000) return@post
            if (!preview) lastAutomatic = now
            if (context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                notifyStatus(reason)
                return@post
            }
            close()
            val request = generation
            native(preview, reason == PopupReason.ISLAND_PREVIEW) nativeResult@{ shown ->
                if (request != generation) return@nativeResult
                DeviceRepository.update {
                    it.copy(nativePopupStatus = if (shown) text(R.string.native_popup_submitted) else text(R.string.native_popup_fallback))
                }
                if (shown) {
                    DeviceRepository.log(strings(R.string.native_popup_submitted_reason, strings(reason.labelRes)))
                } else if (preview) {
                    DeviceRepository.message(R.string.native_popup_fallback)
                } else {
                    notifyStatus(reason)
                }
                DeviceRepository.saveDiagnostics()
            }
        }
    }

    @MainThread
    internal fun onLidOpened(presentation: Int) {
        val state = DeviceRepository.state.value
        if (!state.popupEnabled) return
        // Treat audio connecting immediately after this lid event as the same opening.
        lastAutomatic = android.os.SystemClock.elapsedRealtime()
        when (presentation) {
            HubBundles.LID_POPUP_NATIVE -> DeviceRepository.log(strings(R.string.native_popup_lid_submitted))
            HubBundles.LID_POPUP_NOTIFICATION -> {
                close()
                notifyStatus(PopupReason.LID_OPEN)
            }
        }
    }

    private fun notifyStatus(reason: PopupReason) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(11)
        val pending = PendingIntent.getActivity(
            context,
            11,
            Intent(context, DeviceSettingsActivity::class.java)
                .putExtra("device_address", DeviceRepository.state.value.address),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(
            11,
            NotificationCompat.Builder(context, HubWire.LID_CHANNEL)
                .setSmallIcon(R.drawable.ic_headphones)
                .setContentTitle("${DeviceRepository.state.value.name} · ${strings(reason.labelRes)}")
                .setContentText(DeviceRepository.batterySummary())
                .setContentIntent(pending)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setShowWhen(true)
                .setAutoCancel(true)
                .build(),
        )
    }

    fun close(animated: Boolean = false) {
        val cancel = {
            generation++
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) cancel() else handler.post { cancel() }
    }
}
