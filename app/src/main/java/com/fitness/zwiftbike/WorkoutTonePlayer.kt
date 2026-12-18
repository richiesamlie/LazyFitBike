package com.fitness.zwiftbike

import android.media.AudioManager
import android.media.ToneGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Thread-safe audio tone generator for 3-2-1 interval countdowns,
 * step start alerts, and workout completion fanfare.
 * Uses Android's built-in [ToneGenerator] with lazy initialization and synchronized teardown.
 */
class WorkoutTonePlayer {

    private val lock = Any()
    private var toneGenerator: ToneGenerator? = null
    @Volatile
    private var isReleased = false

    private fun playToneSafe(toneType: Int, durationMs: Int) {
        synchronized(lock) {
            if (isReleased) return
            if (toneGenerator == null) {
                toneGenerator = runCatching {
                    ToneGenerator(AudioManager.STREAM_MUSIC, 100)
                }.getOrNull()
            }
            runCatching {
                toneGenerator?.startTone(toneType, durationMs)
            }
        }
    }

    /**
     * Plays a crisp pip tone for countdown seconds (3, 2, 1).
     */
    fun playCountdownPip() {
        playToneSafe(ToneGenerator.TONE_CDMA_PIP, 120)
    }

    /**
     * Plays a high-pitch transition alert tone when an interval starts.
     */
    fun playStepTransitionChime() {
        playToneSafe(ToneGenerator.TONE_PROP_BEEP2, 350)
    }

    /**
     * Plays a celebratory multi-note fanfare upon completing a full workout.
     */
    fun playWorkoutCompletedFanfare(scope: CoroutineScope) {
        scope.launch(Dispatchers.Default) {
            try {
                playToneSafe(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 200)
                delay(220)
                playToneSafe(ToneGenerator.TONE_PROP_BEEP2, 250)
                delay(270)
                playToneSafe(ToneGenerator.TONE_CDMA_HIGH_L, 450)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Releases audio hardware resources safely across concurrent callers.
     */
    fun release() {
        val toRelease = synchronized(lock) {
            isReleased = true
            val current = toneGenerator
            toneGenerator = null
            current
        }
        runCatching {
            toRelease?.release()
        }
    }
}
