package dev.redstar.phoneasaudio

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import kotlinx.coroutines.flow.update

/** Serialize preference edits with calibration completion on the playback thread.
 * One edit persists the selected format, all raw options and optional one-step undo. */
internal object AudioSettings {
    private fun preferences(context: Context) = context.getSharedPreferences("usb_audio", Context.MODE_PRIVATE)

    @Synchronized fun load(context: Context) {
        val saved = preferences(context).all
        val quality = AudioQuality.fromSettings(
            saved["sampleRate"] as? Int ?: AudioQuality.Default.sampleRate,
            saved["bitDepth"] as? Int ?: AudioQuality.Default.bitDepth, Build.VERSION.SDK_INT,
        )
        val tuning = AudioTuning.fromSettings(saved, quality)
        val undo = PlaybackSettings(saved["undoStart"] as? Int ?: -1, saved["undoBuffer"] as? Int ?: -1,
            saved["undoFast"] as? Boolean ?: false).takeIf {
            saved["undoFast"] is Boolean && it.applyTo(tuning).error(quality) == null && it != PlaybackSettings(tuning)
        }
        Bridge.state.update {
            if (it.canChangeQuality) it.copy(quality = quality, tuning = tuning, previousPlayback = undo) else it
        }
    }

    fun manual(context: Context, quality: AudioQuality, settings: AudioTuning) {
        if (AudioQuality.supportsDepth(quality.bitDepth, Build.VERSION.SDK_INT)) {
            change(context) { it.withQuality(quality, settings) }
        }
    }

    fun undo(context: Context) = change(context) { it.undoCalibration() }

    fun calibrated(context: Context, token: Long, settings: PlaybackSettings, result: CalibrationStatus) =
        change(context) { it.completeCalibration(token, settings, result) }

    @Synchronized private fun change(context: Context, transform: (BridgeState) -> BridgeState) {
        val prefs = preferences(context)
        while (true) {
            val current = Bridge.state.value
            val next = transform(current)
            if (current === next) return
            if (!Bridge.state.compareAndSet(current, next)) continue
            prefs.edit {
                putInt("sampleRate", next.quality.sampleRate)
                putInt("bitDepth", next.quality.bitDepth)
                for ((key, value) in next.tuning.asSettings()) when (value) {
                    is Int -> putInt(key, value)
                    is Boolean -> putBoolean(key, value)
                }
                val undo = next.previousPlayback
                if (undo == null) {
                    remove("undoStart"); remove("undoBuffer"); remove("undoFast")
                } else {
                    putInt("undoStart", undo.startMs)
                    putInt("undoBuffer", undo.bufferMs)
                    putBoolean("undoFast", undo.requestFast)
                }
            }
            return
        }
    }
}
