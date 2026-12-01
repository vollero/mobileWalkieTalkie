package io.github.vollero.outingradio

import android.content.Context
import android.media.*
import android.os.Process
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.sin

internal class HeadsetAudio(
    context: Context,
    private val captured: (ShortArray, Long) -> Unit,
    private val interrupted: (String) -> Unit,
    private val ready: () -> Unit
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val executor = context.mainExecutor
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes).setOnAudioFocusChangeListener { change ->
            if (change < 0 && started) interrupted("Audio interrupted. Resume when ready.")
        }.build()
    private var headsetId = -1
    @Volatile private var generation = 0
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var started = false
    private val recordingChanges = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            val session = recorder?.audioSessionId ?: return
            if (started && configs.any { it.clientAudioSessionId == session && it.isClientSilenced })
                interrupted("Another app is using the microphone. Resume when ready.")
        }
    }
    private val route = AudioManager.OnCommunicationDeviceChangedListener { device ->
        if (started && device?.id == headsetId && player == null) openStreams()
        else if (started && player != null && device?.id != headsetId)
            interrupted("Headset disconnected. Reconnect and resume.")
    }
    private val routeTimeout = Runnable {
        if (started && player == null) interrupted("Bluetooth audio route unavailable. Reconnect and resume.")
    }
    fun start() {
        started = true
        val headset = audio.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
        if (headset == null) { interrupted("Connect a Bluetooth headset with a microphone, then resume."); return }
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            interrupted("Audio is in use. Resume when ready."); return
        }
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        headsetId = headset.id
        audio.addOnCommunicationDeviceChangedListener(executor, route)
        if (!audio.setCommunicationDevice(headset)) { interrupted("Could not select headset. Reconnect and resume."); return }
        if (audio.communicationDevice?.id == headsetId) openStreams()
        else Outing.main.postDelayed(routeTimeout, 5000)
    }
    private fun openStreams() {
        runCatching {
            val format = AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            val output = AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(format.setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(32000, AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            player = output
            check(output.setPreferredDevice(audio.communicationDevice))
            output.setStartThresholdInFrames(SAMPLES)
            output.play()
            val input = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(format.setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(3840, AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))).build()
            recorder = input
            input.registerAudioRecordingCallback(executor, recordingChanges)
            input.startRecording()
            check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val id = ++generation
            Thread({ read(input, id) }, "Headset capture").start()
            ready()
        }.onFailure { interrupted("Could not open headset audio. Reconnect and resume.") }
    }
    private fun read(input: AudioRecord, id: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var missingRouteFrames = 0
        while (generation == id) {
            val samples = ShortArray(SAMPLES)
            var offset = 0
            while (offset < SAMPLES && generation == id) {
                val n = input.read(samples, offset, SAMPLES - offset)
                if (n <= 0) {
                    Outing.main.post { if (id == generation) interrupted("Microphone interrupted. Resume when ready.") }
                    return
                }
                offset += n
            }
            if (generation != id) return
            val routeType = input.routedDevice?.type
            if (routeType != AudioDeviceInfo.TYPE_BLUETOOTH_SCO && routeType != AudioDeviceInfo.TYPE_BLE_HEADSET) {
                if (++missingRouteFrames > 50) {
                    Outing.main.post { if (id == generation) interrupted("Headset microphone unavailable. Reconnect and resume.") }
                    return
                }
                continue
            }
            missingRouteFrames = 0
            val now = System.currentTimeMillis()
            Outing.main.post { if (id == generation && System.currentTimeMillis() - now < 150) captured(samples, now) }
        }
    }
    fun play(frame: ByteArray) {
        if (frame.size != FRAME_BYTES || !started || audio.communicationDevice?.id != headsetId) return
        val age = System.currentTimeMillis() - ByteBuffer.wrap(frame).long
        if (age in -500..1000) player?.write(frame, 8, SAMPLES * 2, AudioTrack.WRITE_NON_BLOCKING)
    }
    fun beep() {
        if (!started || audio.communicationDevice?.id != headsetId) return
        val tone = ShortArray(1280) { (2200 * sin(it * 2 * PI * 440 / SAMPLE_RATE)).toInt().toShort() }
        player?.write(tone, 0, tone.size, AudioTrack.WRITE_NON_BLOCKING)
    }
    fun stop() {
        started = false
        generation++
        Outing.main.removeCallbacks(routeTimeout)
        runCatching { audio.removeOnCommunicationDeviceChangedListener(route) }
        recorder?.let { runCatching { it.unregisterAudioRecordingCallback(recordingChanges) }; runCatching { it.stop() }; it.release() }
        recorder = null
        player?.let { runCatching { it.pause(); it.flush() }; it.release() }
        player = null
        if (headsetId != -1) {
            audio.clearCommunicationDevice()
            audio.mode = AudioManager.MODE_NORMAL
        }
        audio.abandonAudioFocusRequest(focus)
    }
}
