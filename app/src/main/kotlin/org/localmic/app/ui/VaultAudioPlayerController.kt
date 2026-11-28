package org.localmic.app.ui

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class AudioPlaybackUiState(
    val activeTranscriptId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
)

/**
 * Lazily instantiates Media3 [ExoPlayer] strictly on [Dispatchers.Main] for inline Pro Audio Vault
 * scrubbing and 50ms playhead telemetry updates.
 */
class VaultAudioPlayerController(context: Context) {

    private val appContext: Context = context.applicationContext
    private val mainScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(AudioPlaybackUiState())
    val state: StateFlow<AudioPlaybackUiState> = _state.asStateFlow()

    private var player: ExoPlayer? = null
    private var pollJob: Job? = null
    private var isReleased: Boolean = false

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            syncSnapshotFromPlayer()
            if (isPlaying) {
                startPlayheadPolling()
            } else {
                stopPlayheadPolling()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val activePlayer = player ?: return
            when (playbackState) {
                Player.STATE_READY -> {
                    syncSnapshotFromPlayer()
                }

                Player.STATE_ENDED -> {
                    stopPlayheadPolling()
                    val resolvedDuration = resolveDurationMs(activePlayer)
                    _state.update { current ->
                        current.copy(
                            isPlaying = false,
                            positionMs = resolvedDuration,
                            durationMs = resolvedDuration,
                        )
                    }
                }

                Player.STATE_IDLE -> {
                    stopPlayheadPolling()
                }

                Player.STATE_BUFFERING -> {
                    syncSnapshotFromPlayer()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            stopPlayheadPolling()
            _state.update { current -> current.copy(isPlaying = false) }
        }
    }

    fun togglePlayPause(transcriptId: String, filePath: String) {
        mainScope.launch {
            if (isReleased) return@launch
            val audioFile = File(filePath)
            if (!audioFile.isFile || audioFile.length() <= 0L) {
                stopInternal()
                return@launch
            }

            val exo = getOrCreatePlayerOnMain()
            val currentState = _state.value

            if (currentState.activeTranscriptId == transcriptId && exo.mediaItemCount > 0) {
                if (exo.isPlaying) {
                    exo.pause()
                    syncSnapshotFromPlayer()
                } else {
                    val dur = resolveDurationMs(exo)
                    val atEnd = exo.playbackState == Player.STATE_ENDED ||
                        (dur > 0L && exo.currentPosition >= dur)
                    if (atEnd) {
                        exo.seekTo(0L)
                    }
                    if (exo.playbackState == Player.STATE_IDLE) {
                        exo.prepare()
                    }
                    exo.play()
                    syncSnapshotFromPlayer()
                }
            } else {
                stopPlayheadPolling()
                _state.value = AudioPlaybackUiState(
                    activeTranscriptId = transcriptId,
                    isPlaying = false,
                    positionMs = 0L,
                    durationMs = 0L,
                )
                val mediaItem = MediaItem.fromUri(Uri.fromFile(audioFile))
                exo.setMediaItem(mediaItem)
                exo.prepare()
                exo.play()
                syncSnapshotFromPlayer()
            }
        }
    }

    fun seekToFraction(fraction: Float) {
        mainScope.launch {
            if (isReleased) return@launch
            val exo = player ?: return@launch
            val clampedFraction = fraction.coerceIn(0.0f, 1.0f)
            val dur = resolveDurationMs(exo)
            if (dur <= 0L) return@launch
            val targetPositionMs = (dur.toFloat() * clampedFraction).toLong().coerceIn(0L, dur)
            exo.seekTo(targetPositionMs)
            _state.update { current ->
                current.copy(
                    positionMs = targetPositionMs,
                    durationMs = dur,
                )
            }
        }
    }

    fun stop() {
        mainScope.launch {
            if (isReleased) return@launch
            stopInternal()
        }
    }

    fun release() {
        if (isReleased) return
        isReleased = true
        pollJob?.cancel()
        pollJob = null
        val releaseScope = CoroutineScope(Dispatchers.Main.immediate)
        releaseScope.launch {
            player?.let { existing ->
                existing.removeListener(playerListener)
                existing.release()
            }
            player = null
            _state.value = AudioPlaybackUiState()
        }
        mainScope.cancel()
    }

    private fun getOrCreatePlayerOnMain(): ExoPlayer {
        player?.let { return it }
        return ExoPlayer.Builder(appContext).build().also { created ->
            created.addListener(playerListener)
            player = created
        }
    }

    private fun stopInternal() {
        stopPlayheadPolling()
        player?.let { existing ->
            existing.stop()
            existing.clearMediaItems()
        }
        _state.value = AudioPlaybackUiState()
    }

    private fun startPlayheadPolling() {
        if (pollJob?.isActive == true) return
        pollJob = mainScope.launch {
            while (isActive) {
                val exo = player ?: break
                if (!exo.isPlaying) break
                syncSnapshotFromPlayer()
                delay(PLAYHEAD_POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopPlayheadPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun syncSnapshotFromPlayer() {
        val exo = player ?: return
        val dur = resolveDurationMs(exo)
        val pos = exo.currentPosition.coerceAtLeast(0L).let { raw ->
            if (dur > 0L) raw.coerceAtMost(dur) else raw
        }
        _state.update { current ->
            if (current.activeTranscriptId == null) {
                current
            } else {
                current.copy(
                    isPlaying = exo.isPlaying,
                    positionMs = pos,
                    durationMs = dur,
                )
            }
        }
    }

    private fun resolveDurationMs(exo: ExoPlayer): Long {
        val raw = exo.duration
        return if (raw != C.TIME_UNSET && raw > 0L) {
            raw
        } else {
            _state.value.durationMs.coerceAtLeast(0L)
        }
    }

    companion object {
        const val PLAYHEAD_POLL_INTERVAL_MS = 50L
    }
}
