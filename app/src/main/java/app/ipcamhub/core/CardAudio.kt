package app.ipcamhub.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One capture of the capture card's sound (a USB audio input), shared by everything that needs it:
 * the recorder/streamer ([UvcAudioSource]) and the phone speaker ([CardAudioMonitor]).
 * The UAC audio input is managed by Android's audio HAL, independently of the UVC video interface.
 */
object CardAudio {
    private const val TAG = "CardAudio"

    fun interface Listener {
        /** Called on the capture thread with 16-bit PCM. [ptsUs] uses the same clock as video frames. */
        fun onPcm(pcm: ByteArray, size: Int, rate: Int, channels: Int, ptsUs: Long)
    }

    private data class PcmFormat(val rate: Int, val channels: Int) {
        val inputMask: Int
            get() = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private var record: AudioRecord? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    /** Loudest sample since the last time it was read (0..32767). */
    @Volatile
    var levelPeak = 0
        private set

    /** Starts delivering sound to [listener]. False when there is no usable USB input or no permission. */
    @Synchronized
    fun add(context: Context, listener: Listener): Boolean {
        if (!UvcAudioSource.hasPermission(context)) {
            Log.w(TAG, "RECORD_AUDIO permission is not granted")
            return false
        }
        if (record == null) {
            val device = UvcAudioSource.findUsbInput(context)
            if (device == null) {
                Log.w(TAG, "no USB audio input source is exposed by Android")
                return false
            }
            if (!open(device)) return false
        }
        listeners.addIfAbsent(listener)
        return true
    }

    @Synchronized
    fun remove(listener: Listener) {
        listeners.remove(listener)
        if (listeners.isEmpty()) close()
    }

    @android.annotation.SuppressLint("MissingPermission") // checked in add()
    private fun open(device: AudioDeviceInfo): Boolean {
        // USB capture cards commonly expose 48 kHz stereo. Try progressively simpler UAC PCM modes
        // rather than assuming the first advertised format is accepted by the phone's audio HAL.
        val rates = device.sampleRates.toSet()
        val channels = device.channelCounts.toSet()
        val candidateRates = listOf(48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000)
        val candidates = candidateRates.flatMap { rate ->
            listOf(2, 1)
                .filter { count ->
                    (rates.isEmpty() || rate in rates) && (channels.isEmpty() || count in channels)
                }
                .map { count -> PcmFormat(rate, count) }
        }

        for (format in candidates) {
            val minBuffer = AudioRecord.getMinBufferSize(
                format.rate, format.inputMask, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) {
                Log.d(TAG, "unsupported USB PCM format: ${format.rate} Hz, ${format.channels} ch")
                continue
            }

            val recordBuffer = maxOf(minBuffer * 2, format.rate * format.channels * 2 / 10)
            val candidate = try {
                AudioRecord.Builder()
                    // DEFAULT allows the platform USB audio policy to select the external UAC input.
                    .setAudioSource(MediaRecorder.AudioSource.DEFAULT)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(format.rate)
                            .setChannelMask(format.inputMask)
                            .build()
                    )
                    .setBufferSizeInBytes(recordBuffer)
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord creation failed for ${format.rate} Hz/${format.channels} ch", e)
                null
            } ?: continue

            if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord not initialized for ${format.rate} Hz/${format.channels} ch")
                candidate.release()
                continue
            }

            // setPreferredDevice is only a preference. Check its return and then inspect the
            // actual routed device after recording has started.
            if (!candidate.setPreferredDevice(device)) {
                Log.w(TAG, "Android rejected USB input route to ${device.productName}")
                candidate.release()
                continue
            }

            try {
                candidate.startRecording()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord could not start for ${format.rate} Hz/${format.channels} ch", e)
                candidate.release()
                continue
            }
            if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                Log.w(TAG, "AudioRecord did not enter RECORDSTATE_RECORDING")
                runCatching { candidate.stop() }
                candidate.release()
                continue
            }

            val routed = candidate.routedDevice
            if (routed != null && routed.id != device.id) {
                Log.w(TAG, "wrong input route: requested ${device.productName}, actual ${routed.productName}")
                runCatching { candidate.stop() }
                candidate.release()
                continue
            }

            Log.i(
                TAG,
                "USB capture active: ${device.productName}, ${format.rate} Hz, ${format.channels} ch; " +
                    "actual input route=${routed?.productName ?: "not reported"}"
            )
            record = candidate
            running = true

            val chunkBytes = maxOf(minBuffer, format.rate * format.channels * 2 / 50) // at least 20 ms
            thread = Thread({
                val buffer = ByteArray(chunkBytes)
                var chunks = 0
                while (running) {
                    val count = candidate.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (count < 0) {
                        Log.e(TAG, "USB AudioRecord.read failed: $count")
                        break
                    }
                    if (count == 0) continue

                    var peak = 0
                    var index = 0
                    while (index + 1 < count) {
                        val sample = kotlin.math.abs(
                            ((buffer[index + 1].toInt() shl 8) or (buffer[index].toInt() and 0xff))
                                .toShort().toInt()
                        )
                        if (sample > peak) peak = sample
                        index += 2
                    }
                    if (peak > levelPeak) levelPeak = peak
                    if (++chunks % 250 == 0) {
                        Log.d(TAG, "USB audio PCM peak ${takeLevel()} / 32767")
                    }

                    val ptsUs = System.nanoTime() / 1000 -
                        count / (2L * format.channels) * 1_000_000L / format.rate
                    for (listener in listeners) {
                        try {
                            listener.onPcm(buffer, count, format.rate, format.channels, ptsUs)
                        } catch (e: Exception) {
                            Log.e(TAG, "USB audio listener failed", e)
                        }
                    }
                }
                if (running) {
                    Log.e(TAG, "USB audio capture thread stopped unexpectedly")
                    running = false
                }
            }, "card-audio").apply {
                isDaemon = true
                start()
            }
            return true
        }

        Log.e(TAG, "no compatible USB PCM input format could be opened")
        return false
    }

    fun takeLevel(): Int = levelPeak.also { levelPeak = 0 }

    private fun close() {
        running = false
        val activeThread = thread
        try {
            record?.stop() // unblocks a pending READ_BLOCKING
        } catch (_: Exception) {
        }
        if (activeThread != null && activeThread !== Thread.currentThread()) {
            activeThread.join(500)
        }
        thread = null
        record?.release()
        record = null
        Log.i(TAG, "USB audio capture stopped")
    }
}

/** Plays capture-card sound through the phone's built-in speaker, not a USB loopback/sink. */
class CardAudioMonitor(private val context: Context) : CardAudio.Listener {
    @Volatile
    private var track: AudioTrack? = null

    fun start(): Boolean = CardAudio.add(context, this)

    fun stop() {
        CardAudio.remove(this)
        track?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            it.release()
        }
        track = null
    }

    override fun onPcm(pcm: ByteArray, size: Int, rate: Int, channels: Int, ptsUs: Long) {
        val output = track ?: runCatching { build(rate, channels) }
            .onFailure { Log.e("CardAudio", "could not initialize audio playback", it) }
            .getOrNull()
            ?.also { track = it }
            ?: return

        val written = output.write(pcm, 0, size, AudioTrack.WRITE_BLOCKING)
        if (written < 0) {
            Log.e("CardAudio", "AudioTrack.write failed: $written")
        } else if (written != size) {
            Log.w("CardAudio", "partial AudioTrack write: $written / $size bytes")
        }
    }

    private fun build(rate: Int, channels: Int): AudioTrack {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuffer = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        check(minBuffer > 0) { "Unsupported AudioTrack format: $rate Hz, $channels channels" }

        val output = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuffer * 2, rate * channels * 2 / 10))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (output.state != AudioTrack.STATE_INITIALIZED) {
            output.release()
            error("AudioTrack is not initialized")
        }

        val speaker = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && it.isSink
        }
        if (speaker != null) {
            if (!output.setPreferredDevice(speaker)) {
                Log.w("CardAudio", "Android rejected built-in speaker output routing")
            }
        } else {
            Log.w("CardAudio", "built-in speaker not listed; using Android's default audio output")
        }

        output.play()
        val routed = output.routedDevice
        Log.i(
            "CardAudio",
            "playback active at $rate Hz/$channels ch; actual output route=${routed?.productName ?: "not reported"}"
        )
        return output
    }
}
