package com.reproductor.audiolibros

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import android.util.AtomicFile
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in elapsed-time test, skipped by the normal suite. For a full day pass
 * -e continuitySoakSeconds 86400 to am instrument. An optional
 * -e continuitySoakSourcePath /readable/local/audio.mp3 uses a device fixture;
 * otherwise the packaged 320 kbps MP3 exercises decoding and unchanged repeat-one.
 *
 * Reports service/controller continuity and durable checkpoints. It does not
 * measure physical sound, Bluetooth reliability, battery life or process death.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class LongPlaybackSoakInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun localAudioKeepsAdvancingForTheRequestedRealDuration() {
        val arguments = InstrumentationRegistry.getArguments()
        val durationArgument = arguments.getString("continuitySoakSeconds")
        assumeTrue("Set continuitySoakSeconds to opt into real-time endurance testing", durationArgument != null)
        val durationSeconds = requireNotNull(durationArgument).toLong()
        require(durationSeconds in 10..604_800) { "continuitySoakSeconds must be between 10 s and 7 days" }
        PlaybackTestContract.grantRuntimePermissions(instrumentation)
        val suppliedSource = arguments.getString("continuitySoakSourcePath")
        val source = suppliedSource?.let(::File) ?: File(context.filesDir, "continuity-soak-320kbps.mp3")
        if (suppliedSource == null) {
            instrumentation.context.assets.open("silence-320kbps.mp3").use { input ->
                source.outputStream().use(input::copyTo)
            }
        }
        require(source.isFile && source.canRead()) { "The soak source must be a readable local file" }
        val evidenceDirectory = File(context.getExternalFilesDir(null) ?: context.filesDir, "validation")
        check(evidenceDirectory.exists() || evidenceDirectory.mkdirs())
        val evidence = AtomicFile(File(evidenceDirectory, "continuity-soak.json"))
        val runId = arguments.getString("continuityRunId") ?: "manual-${System.currentTimeMillis()}"
        val maxNonPlayingMs = (arguments.getString("continuityMaxNonPlayingSeconds")?.toLong() ?: 30L) * 1_000L
        require(maxNonPlayingMs in 1_000..3_600_000) { "Non-playing limit must be 1..3600 seconds" }
        val samples = JSONArray()
        val errors = CopyOnWriteArrayList<String>()
        val states = CopyOnWriteArrayList<Int>()
        val stateCount = AtomicLong()
        val errorCount = AtomicLong()
        val measuring = AtomicBoolean(false)
        val idleCount = AtomicLong()
        val endedCount = AtomicLong()
        val report = JSONObject()
            .put("requestedDurationSeconds", durationSeconds)
            .put("runId", runId)
            .put("assistedTest", true)
            .put("instrumentationAndControllerRemainConnected", true)
            .put("maxConsecutiveNonPlayingMs", maxNonPlayingMs)
            .put("sourceName", source.name)
            .put("startedAtUnixMs", System.currentTimeMillis())
            .put("elapsedRealtimeMs", 0)
            .put("physicalAudioMeasured", false)
            .put("audioCountersAreServiceLifetime", true)
            .put("audioDiagnosticsDelivery", "Service counters, sampled during playback and after the final AudioTrack release")
            .put("samples", samples)
            .put("status", "starting")
        writeReport(evidence, report)
        Log.i(TAG, "Soak evidence: ${evidence.baseFile.absolutePath}")

        context.startActivity(Intent().setComponent(PlaybackTestContract.activity(context)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val future = onMain {
            MediaController.Builder(context,
                SessionToken(context, PlaybackTestContract.service(context))).buildAsync()
        }
        var controller: MediaController? = null
        var beganAt = 0L
        var endedAt = 0L
        val testMediaId = "continuity-soak-${System.nanoTime()}"
        try {
            val active = future.get(15, TimeUnit.SECONDS)
            controller = active
            await { active.sessionExtras.getBoolean(PlaybackTestContract.STATE_RESTORED) }
            // Establish a new playing transition even if another track was already active.
            onMain { active.pause() }
            await { !active.isPlaying && !active.sessionExtras.getBoolean(PlaybackTestContract.AUDIO_IS_PLAYING) }
            val requestedAt = onMain {
                val now = SystemClock.elapsedRealtime()
                active.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        stateCount.incrementAndGet()
                        if (measuring.get() && playbackState == Player.STATE_IDLE) idleCount.incrementAndGet()
                        if (measuring.get() && playbackState == Player.STATE_ENDED) endedCount.incrementAndGet()
                        if (states.size >= 100) states.removeAt(0)
                        states.add(playbackState)
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        errorCount.incrementAndGet()
                        if (errors.size >= 100) errors.removeAt(0)
                        errors.add("${error.errorCodeName}: ${error.message}")
                    }
                })
                active.setMediaItem(MediaItem.Builder()
                    .setMediaId(testMediaId)
                    .setUri(Uri.fromFile(source)).build(), 0)
                active.prepare()
                active.play()
                now
            }
            await { active.isPlaying && active.currentPosition > 0 }
            shell("input keyevent KEYCODE_HOME")
            shell("input keyevent KEYCODE_SLEEP")
            val screenDeadline = SystemClock.elapsedRealtime() + 5_000
            while (context.getSystemService(PowerManager::class.java).isInteractive &&
                SystemClock.elapsedRealtime() < screenDeadline) Thread.sleep(100)
            val screenOff = !context.getSystemService(PowerManager::class.java).isInteractive
            report.put("screenOffAfterSleepRequest", screenOff)
            assertTrue("Screen remained interactive after sleep request", screenOff)
            // Wait for the service to publish output for this run. Controller state alone
            // can advance before the first coalesced diagnostics message arrives.
            await("active output diagnostics for the selected track") {
                val extras = active.sessionExtras
                active.currentMediaItem?.mediaId == testMediaId && active.isPlaying &&
                    extras.getBoolean(PlaybackTestContract.AUDIO_IS_PLAYING) &&
                    extras.getLong(PlaybackTestContract.AUDIO_LAST_PLAYING_AT, -1) >= requestedAt &&
                    extras.getInt(PlaybackTestContract.AUDIO_BUFFER_BYTES) > 0
            }
            val outputCheck = onMain {
                val check = SoakOutputCheck(active.sessionExtras, report)
                beganAt = SystemClock.elapsedRealtime()
                measuring.set(true)
                check
            }
            var previousPosition = onMain { active.currentPosition }
            var lastProgressAt = beganAt
            var lastCheckpointProgressAt = beganAt
            var lastCheckpointTimestamp = 0L
            var lastCheckpointPollAt = 0L
            var expectedGeneration: Long? = null
            var expectedQueueToken: String? = null
            var observedCheckpoints = 0
            var nextReportAt = beganAt
            var maximumProgressGapMs = 0L
            var observedLoops = 0L
            var nonPlayingSince: Long? = null
            var totalNonPlayingMs = 0L
            var totalBufferingMs = 0L
            var previousSampleAt = beganAt
            var previousPlaying = true
            var previousBuffering = false
            var sampleCount = 0L
            var interactiveSamples = 0L
            var interactiveSince: Long? = null
            report.put("status", "running")
                .put("sourceDurationMs", onMain { active.duration })
            while (SystemClock.elapsedRealtime() - beganAt < durationSeconds * 1_000) {
                val now = SystemClock.elapsedRealtime()
                val sample = onMain {
                    assertTrue("The media session disconnected", active.isConnected)
                    assertTrue("Playback intent changed during the soak", active.playWhenReady)
                    assertEquals(testMediaId, active.currentMediaItem?.mediaId)
                    assertNull(active.playerError)
                    assertEquals(Player.REPEAT_MODE_ONE, active.repeatMode)
                    val diagnostics = active.sessionExtras
                    outputCheck.verify(diagnostics)
                    val position = active.currentPosition
                    val duration = active.duration
                    if (position != previousPosition) {
                        maximumProgressGapMs = maxOf(maximumProgressGapMs, now - lastProgressAt)
                        lastProgressAt = now
                    }
                    if (position < previousPosition && duration > 0 &&
                        previousPosition > duration / 2 && position < duration / 2) observedLoops++
                    previousPosition = position
                    JSONObject().put("elapsedRealtimeMs", now - beganAt)
                        .put("positionMs", position)
                        .put("isPlaying", active.isPlaying)
                        .put("playbackState", active.playbackState)
                        .put("isInteractive", context.getSystemService(PowerManager::class.java).isInteractive)
                        .put("audioUnderrunsServiceLifetime", diagnostics.getLong(PlaybackTestContract.AUDIO_UNDERRUNS))
                        .put("audioSinkErrorsServiceLifetime", diagnostics.getLong(PlaybackTestContract.AUDIO_SINK_ERRORS))
                        .put("outputBufferBytes", diagnostics.getInt(PlaybackTestContract.AUDIO_BUFFER_BYTES))
                }
                val interval = (now - previousSampleAt).coerceAtLeast(0)
                if (!previousPlaying) totalNonPlayingMs += interval
                if (previousBuffering) totalBufferingMs += interval
                val playing = sample.getBoolean("isPlaying")
                if (sample.getBoolean("isInteractive")) {
                    interactiveSamples++
                    if (interactiveSince == null) interactiveSince = now
                } else interactiveSince = null
                report.put("interactiveSampleCount", interactiveSamples)
                assertTrue("Screen remained interactive for 5 seconds", interactiveSince?.let { now - it < 5_000 } ?: true)
                val buffering = sample.getInt("playbackState") == Player.STATE_BUFFERING
                if (playing) nonPlayingSince = null else if (nonPlayingSince == null) nonPlayingSince = now
                assertTrue("Playback was not playing for longer than the configured limit",
                    nonPlayingSince?.let { now - it < maxNonPlayingMs } ?: true)
                previousPlaying = playing
                previousBuffering = buffering
                previousSampleAt = now
                report.put("estimatedNonPlayingMs", totalNonPlayingMs)
                    .put("estimatedBufferingMs", totalBufferingMs)
                assertTrue("Unexpected player errors: $errors", errors.isEmpty())
                assertEquals("Playback entered IDLE", 0L, idleCount.get())
                assertEquals("Playback entered ENDED", 0L, endedCount.get())
                assertTrue("No observed position progress for 30 s", now - lastProgressAt < 30_000)
                val checkpointPollInterval = if (observedCheckpoints < 2) 1_000 else 5_000
                if (now - lastCheckpointPollAt >= checkpointPollInterval) {
                    if (expectedQueueToken == null) {
                        val queue = readPublishedJson("playback_queue.json")
                        if (queue?.optJSONArray("items")?.optJSONObject(0)?.optString("mediaId") == testMediaId) {
                            expectedGeneration = queue.optLong("generation")
                            expectedQueueToken = queue.optString("queueToken").takeIf { it.isNotEmpty() }
                        }
                    }
                    val checkpoint = runCatching {
                        readPublishedJson("playback_checkpoint.json")?.takeIf {
                            expectedQueueToken != null && it.optString("queueToken") == expectedQueueToken &&
                                it.optLong("generation") == expectedGeneration && it.optInt("index", -1) == 0 &&
                                it.optBoolean("desiredPlaying")
                        }
                    }.getOrNull()
                    val timestamp = checkpoint?.optLong("savedAtMs") ?: 0L
                    if (timestamp != 0L && timestamp != lastCheckpointTimestamp) {
                        lastCheckpointTimestamp = timestamp
                        lastCheckpointProgressAt = now
                        observedCheckpoints++
                    }
                    sample.put("checkpointPositionMs", checkpoint?.optLong("positionMs") ?: JSONObject.NULL)
                        .put("checkpointSavedAtMs", timestamp)
                    lastCheckpointPollAt = now
                }
                // Controller position can be extrapolated locally. Require the
                // remote service's durable heartbeat as an independent signal.
                assertTrue("The durable checkpoint stopped advancing for 60 s",
                    now - lastCheckpointProgressAt < 60_000)
                if (now >= nextReportAt) {
                    if (samples.length() >= 120) samples.remove(0)
                    samples.put(sample)
                    sampleCount++
                    report.put("elapsedRealtimeMs", now - beganAt)
                        .put("sampleCount", sampleCount)
                        .put("retainedSampleLimit", 120)
                        .put("observedLoops", observedLoops)
                        .put("maximumObservedProgressGapMs", maximumProgressGapMs)
                        .put("observedCheckpoints", observedCheckpoints)
                    writeReport(evidence, report)
                    nextReportAt = now + 30_000
                }
                Thread.sleep(minOf(1_000, (durationSeconds * 1_000 - (now - beganAt)).coerceAtLeast(1)))
            }
            onMain {
                assertTrue("The media session disconnected", active.isConnected)
                assertTrue("Playback intent changed at the end of the soak", active.playWhenReady)
                assertNull(active.playerError)
                outputCheck.verify(active.sessionExtras)
                measuring.set(false)
                endedAt = SystemClock.elapsedRealtime()
                active.stop()
            }
            val finalInterval = (endedAt - previousSampleAt).coerceAtLeast(0)
            if (!previousPlaying) totalNonPlayingMs += finalInterval
            if (previousBuffering) totalBufferingMs += finalInterval
            report.put("estimatedNonPlayingMs", totalNonPlayingMs)
                .put("estimatedBufferingMs", totalBufferingMs)
            assertEquals("Playback entered IDLE", 0L, idleCount.get())
            assertEquals("Playback entered ENDED", 0L, endedCount.get())
            assertEquals("Player errors during playback", 0L, errorCount.get())
            assertTrue("Fewer than two distinct checkpoints belonging to this playback session were observed",
                observedCheckpoints >= 2)
            // An immediate read can still contain a snapshot from before the final
            // render cycle. Wait for the remote sink to finish with this AudioTrack.
            report.put("awaitingFinalAudioDiagnostics", true)
            await("published stop and release of the measured AudioTrack") {
                val extras = active.sessionExtras
                active.isConnected && extras.getInt(PlaybackTestContract.AUDIO_PLAYBACK_STATE) == Player.STATE_IDLE &&
                    extras.getLong(PlaybackTestContract.AUDIO_LAST_STATE_AT, -1) >= endedAt &&
                    extras.getLong(PlaybackTestContract.AUDIO_LAST_TRACK_RELEASE_AT, -1) >= endedAt
            }
            val finalDiagnostics = onMain { active.sessionExtras }
            report.put("awaitingFinalAudioDiagnostics", false)
                .put("audioDiagnosticsDrainMs", SystemClock.elapsedRealtime() - endedAt)
            outputCheck.verify(finalDiagnostics, "during final diagnostics delivery or shutdown")
            report.put("status", "passed")
                .put("observedLoops", observedLoops)
                .put("maximumObservedProgressGapMs", maximumProgressGapMs)
                .put("observedCheckpoints", observedCheckpoints)
                .put("outputBufferBytes", finalDiagnostics.getInt(PlaybackTestContract.AUDIO_BUFFER_BYTES))
        } catch (failure: Throwable) {
            report.put("status", "failed").put("failure", failure.toString())
            throw failure
        } finally {
            if (beganAt > 0) report.put("elapsedRealtimeMs",
                (if (endedAt > 0) endedAt else SystemClock.elapsedRealtime()) - beganAt)
            report.put("finishedAtUnixMs", System.currentTimeMillis())
                .put("playbackStateEventCount", stateCount.get())
                .put("playerErrorCount", errorCount.get())
                .put("idleEventsDuringMeasurement", idleCount.get())
                .put("endedEventsDuringMeasurement", endedCount.get())
                .put("playerErrors", JSONArray(errors))
                .put("playbackStates", JSONArray(states))
            try {
                writeReport(evidence, report)
            } finally {
                onMain {
                    controller?.let { it.pause(); it.clearMediaItems() }
                    MediaController.releaseFuture(future)
                }
            }
        }
    }

    private fun readPublishedJson(name: String): JSONObject? = runCatching {
        // Read only the published file: AtomicFile.openRead() can recover/delete
        // staging files and must not race the remote service's active writer.
        JSONObject(File(context.noBackupFilesDir, name).readText())
    }.getOrNull()

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
    }

    private fun writeReport(file: AtomicFile, report: JSONObject) {
        val output = file.startWrite()
        try {
            output.write(report.toString(2).toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (failure: Throwable) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun await(label: String = "playback condition", condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (onMain(condition)) return
            Thread.sleep(50)
        }
        throw AssertionError("Timed out after 15 s waiting for $label")
    }

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private companion object {
        const val TAG = "LongPlaybackSoakTest"
    }
}

/** A cumulative output event can reveal a short gap between two healthy playback samples. */
internal class SoakOutputCheck(baseline: Bundle, private val report: JSONObject) {
    private val underruns = counter(baseline, PlaybackTestContract.AUDIO_UNDERRUNS)
    private val sinkErrors = counter(baseline, PlaybackTestContract.AUDIO_SINK_ERRORS)

    init {
        report.put("audioUnderrunsAtStart", underruns).put("audioSinkErrorsAtStart", sinkErrors)
    }

    fun verify(snapshot: Bundle, phase: String = "during measured playback") {
        val latestUnderruns = counter(snapshot, PlaybackTestContract.AUDIO_UNDERRUNS)
        val latestSinkErrors = counter(snapshot, PlaybackTestContract.AUDIO_SINK_ERRORS)
        report.put("audioUnderrunsAtEnd", latestUnderruns).put("audioSinkErrorsAtEnd", latestSinkErrors)
        assertEquals("Audio underrun counter changed $phase", underruns, latestUnderruns)
        assertEquals("Audio sink error counter changed $phase", sinkErrors, latestSinkErrors)
    }

    private fun counter(snapshot: Bundle, key: String): Long =
        snapshot.getLong(key, -1L).also { assertTrue("Missing or invalid output counter $key", it >= 0) }
}
