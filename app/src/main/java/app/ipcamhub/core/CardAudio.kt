package app.ipcamhub.core

import android.content.Context
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * One direct USB Audio Class capture shared by preview loopback and the AAC encoder.
 *
 * Unlike AudioRecord, this opens the already-authorised composite USB device and reads its UAC
 * isochronous endpoint through libuac/libusb. That is the same acquisition path used by nExt Camera.
 * PCM callbacks are moved off libusb's event thread before AudioTrack or MediaCodec can block.
 */
object CardAudio {
    private const val TAG = "CardAudio"

    fun interface Listener {
        /** Called on Camora's PCM worker with signed 16-bit little-endian PCM. */
        fun onPcm(pcm: ByteArray, size: Int, rate: Int, channels: Int, ptsUs: Long)
    }

    private data class PcmBlock(
        val pcm: ByteArray,
        val rate: Int,
        val channels: Int,
        val ptsUs: Long,
    )

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val callbackLock = Any()
    private val pcmQueue = ArrayBlockingQueue<PcmBlock>(64)
    private val nativeCallback = NativeUacCallback()
    private val nativeBridge by lazy { NativeUacBridge() }

    @Volatile
    private var usbConnection: UsbDeviceConnection? = null

    @Volatile
    private var dispatchRunning = false

    private var dispatchThread: Thread? = null

    /** Loudest sample since the last time it was read (0..32768). */
    @Volatile
    var levelPeak = 0
        private set

    /**
     * Starts delivering sound to [listener]. The caller must have selected/opened the UVC device;
     * its UsbManager permission is reused for the audio interface of that same composite device.
     */
    @Synchronized
    fun add(context: Context, listener: Listener): Boolean {
        if (listeners.contains(listener)) return true
        if (usbConnection != null) {
            listeners.addIfAbsent(listener)
            return true
        }

        val device = UvcManager.currentUsbDevice()
        if (device == null) {
            Log.w(TAG, "UVC capture device is not open yet; USB audio loopback will retry")
            return false
        }

        val usbManager = context.applicationContext.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!usbManager.hasPermission(device)) {
            Log.w(TAG, "Android has not granted USB permission for the capture card")
            return false
        }

        val connection = try {
            usbManager.openDevice(device)
        } catch (e: Exception) {
            Log.w(TAG, "Could not open the capture card for UAC audio", e)
            null
        } ?: return false

        listeners.addIfAbsent(listener)
        startDispatcher()
        return try {
            val format = nativeBridge.nativeStart(connection.fileDescriptor, nativeCallback)
            check(format != null && format.size >= 2 && format[0] > 0 && format[1] in 1..2) {
                "Native USB Audio Class driver could not start"
            }
            usbConnection = connection
            Log.i(TAG, "Direct USB audio loopback active: ${format[0]} Hz, ${format[1]} channel(s)")
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Direct USB Audio Class startup failed", e)
            listeners.remove(listener)
            runCatching { nativeBridge.nativeStop() }
            stopDispatcherIfUnused()
            connection.close()
            false
        }
    }

    @Synchronized
    fun remove(listener: Listener) {
        listeners.remove(listener)
        // Wait for a callback that was already in progress before the caller releases its encoder
        // or AudioTrack. The worker checks membership again before each callback.
        synchronized(callbackLock) { }
        if (listeners.isEmpty()) closeSession()
    }

    /** Called by JNI. It must stay fast: libusb's event thread must never block on playback/encoding. */
    internal fun enqueueNativePcm(pcm: ByteArray, sampleRate: Int, channels: Int) {
        if (!dispatchRunning || listeners.isEmpty() || pcm.isEmpty()) return
        val durationUs = pcm.size.toLong() / (2L * channels) * 1_000_000L / sampleRate
        val block = PcmBlock(
            pcm = pcm,
            rate = sampleRate,
            channels = channels,
            ptsUs = System.nanoTime() / 1_000L - durationUs,
        )
        if (!pcmQueue.offer(block)) {
            // Keep latency bounded: discard the oldest block instead of building a delayed backlog.
            pcmQueue.poll()
            pcmQueue.offer(block)
            Log.w(TAG, "PCM consumer fell behind; discarded one old audio block")
        }
    }

    fun takeLevel(): Int = levelPeak.also { levelPeak = 0 }

    private fun startDispatcher() {
        if (dispatchThread?.isAlive == true) return
        pcmQueue.clear()
        dispatchRunning = true
        dispatchThread = Thread({
            while (dispatchRunning || pcmQueue.isNotEmpty()) {
                val block = try {
                    pcmQueue.poll(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue

                updatePeak(block.pcm)
                for (listener in listeners) {
                    synchronized(callbackLock) {
                        if (listeners.contains(listener)) {
                            try {
                                listener.onPcm(
                                    block.pcm,
                                    block.pcm.size,
                                    block.rate,
                                    block.channels,
                                    block.ptsUs,
                                )
                            } catch (e: Exception) {
                                Log.e(TAG, "USB audio listener failed", e)
                            }
                        }
                    }
                }
            }
        }, "camora-usb-audio").apply {
            isDaemon = true
            start()
        }
    }

    private fun updatePeak(pcm: ByteArray) {
        var peak = 0
        var index = 0
        while (index + 1 < pcm.size) {
            val sample = ((pcm[index + 1].toInt() shl 8) or (pcm[index].toInt() and 0xff))
                .toShort().toInt()
            peak = maxOf(peak, abs(sample))
            index += 2
        }
        if (peak > levelPeak) levelPeak = peak
    }

    private fun stopDispatcherIfUnused() {
        if (listeners.isNotEmpty()) return
        dispatchRunning = false
        dispatchThread?.join(500)
        dispatchThread = null
        pcmQueue.clear()
    }

    private fun closeSession() {
        // Stop UAC transfers before closing UsbDeviceConnection: libuac wraps its file descriptor.
        runCatching { nativeBridge.nativeStop() }
            .onFailure { Log.w(TAG, "Error stopping native USB audio", it) }
        stopDispatcherIfUnused()
        usbConnection?.close()
        usbConnection = null
        Log.i(TAG, "Direct USB audio loopback stopped")
    }
}

/** Plays capture-card PCM through the phone speaker while the same PCM remains available to encoders. */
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
            .onFailure { Log.e("CardAudio", "Could not initialise loopback speaker", it) }
            .getOrNull()
            ?.also { track = it }
            ?: return

        val written = try {
            output.write(pcm, 0, size, AudioTrack.WRITE_BLOCKING)
        } catch (e: Exception) {
            Log.e("CardAudio", "AudioTrack loopback write failed", e)
            AudioTrack.ERROR_INVALID_OPERATION
        }
        if (written < 0) {
            Log.e("CardAudio", "AudioTrack loopback write failed: $written")
            if (track === output) track = null
            runCatching { output.stop() }
            output.release()
        } else if (written != size) {
            Log.w("CardAudio", "Partial loopback write: $written / $size bytes")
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
            error("AudioTrack is not initialised")
        }

        val speaker = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && it.isSink
        }
        if (speaker != null && !output.setPreferredDevice(speaker)) {
            Log.w("CardAudio", "Android rejected the built-in speaker preference")
        }

        output.play()
        val routed = output.routedDevice
        Log.i(
            "CardAudio",
            "USB audio loopback playback active at $rate Hz/$channels ch; " +
                "actual output route=${routed?.productName ?: "not reported"} (type=${routed?.type})"
        )
        return output
    }
}
