package app.ipcamhub.core

import androidx.annotation.Keep

/**
 * JNI bridge to the UAC 1.0 USB host driver.
 *
 * The USB connection is opened by UsbManager in Kotlin after Android grants
 * permission to the selected UVC capture card. Native code wraps its file
 * descriptor with libusb_wrap_sys_device and streams the card's audio endpoint.
 */
@Keep
internal class NativeUacBridge {
    companion object {
        init {
            System.loadLibrary("camora_uac")
        }
    }

    @Keep
    external fun nativeStart(fileDescriptor: Int, callback: NativeUacCallback): IntArray?

    @Keep
    external fun nativeStop()
}

/** Native callbacks are kept from R8 because JNI resolves onPcm by its name. */
@Keep
internal class NativeUacCallback {
    @Keep
    fun onPcm(pcm: ByteArray, sampleRate: Int, channels: Int) {
        CardAudio.enqueueNativePcm(pcm, sampleRate, channels)
    }
}
