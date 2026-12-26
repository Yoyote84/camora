// nExtCamera/libuac is licensed under Apache-2.0; see libuac/LICENSE.
// The USB Audio Class stream is captured directly through libusb. Android's
// AudioRecord routing is intentionally not used for this path.
#include <jni.h>
#include <android/log.h>
#include <libusb.h>
#include "libuac.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
#include <sys/time.h>

#define TAG "CamoraUac"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct Session {
    JavaVM* vm = nullptr;
    jobject callback = nullptr;
    jmethodID onPcm = nullptr;

    libusb_context* usbContext = nullptr;
    std::shared_ptr<uac::uac_context> context;
    std::shared_ptr<uac::uac_device_handle> deviceHandle;
    std::shared_ptr<uac::uac_stream_handle> streamHandle;

    std::atomic<bool> eventRunning{false};
    std::thread eventThread;

    int sampleRate = 0;
    int channels = 0;
    int inputBytesPerSample = 0;
    int inputBits = 0;
    size_t inputFrameBytes = 0;
    size_t outputChunkBytes = 0;

    std::vector<uint8_t> incompleteInput;
    std::vector<uint8_t> pcmPending;
};

std::mutex gSessionMutex;
std::unique_ptr<Session> gSession;

void deliverPcm(Session* session, const uint8_t* bytes, size_t count) {
    if (!session || count == 0 || !session->vm || !session->callback || !session->onPcm) return;

    JNIEnv* env = nullptr;
    bool attachedHere = false;
    jint state = session->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (state == JNI_EDETACHED) {
        if (session->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            LOGE("Could not attach the USB audio thread to the JVM");
            return;
        }
        attachedHere = true;
    } else if (state != JNI_OK || env == nullptr) {
        LOGE("Could not obtain JNI environment for USB audio callback");
        return;
    }

    jbyteArray array = env->NewByteArray(static_cast<jsize>(count));
    if (array != nullptr) {
        env->SetByteArrayRegion(array, 0, static_cast<jsize>(count),
                                reinterpret_cast<const jbyte*>(bytes));
        if (!env->ExceptionCheck()) {
            env->CallVoidMethod(session->callback, session->onPcm, array,
                                static_cast<jint>(session->sampleRate),
                                static_cast<jint>(session->channels));
        }
        if (env->ExceptionCheck()) {
            LOGE("Exception in NativeUacCallback.onPcm; clearing it");
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
        env->DeleteLocalRef(array);
    } else if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }

    if (attachedHere) session->vm->DetachCurrentThread();
}

int16_t toPcm16(const uint8_t* sample, int bytesPerSample) {
    int64_t value = 0;
    for (int i = 0; i < bytesPerSample; ++i) {
        value |= static_cast<int64_t>(sample[i]) << (8 * i);
    }

    const int bitsInContainer = bytesPerSample * 8;
    const int64_t signBit = static_cast<int64_t>(1) << (bitsInContainer - 1);
    const int64_t fullScale = static_cast<int64_t>(1) << bitsInContainer;
    if ((value & signBit) != 0) value -= fullScale;

    const int shift = std::max(0, bitsInContainer - 16);
    value >>= shift;
    value = std::max<int64_t>(-32768, std::min<int64_t>(32767, value));
    return static_cast<int16_t>(value);
}

// libuac calls this from its libusb event thread with individual isochronous
// packets. Reassemble complete sample frames, convert to signed 16-bit PCM,
// and emit small 20 ms blocks to Kotlin.
void onUsbPcm(Session* session, uint8_t* bytes, unsigned int count) {
    if (!session || !bytes || count == 0 || !session->eventRunning.load()) return;

    session->incompleteInput.insert(session->incompleteInput.end(), bytes, bytes + count);
    const size_t usable = session->incompleteInput.size() -
                          (session->incompleteInput.size() % session->inputFrameBytes);
    if (usable == 0) return;

    const size_t frames = usable / session->inputFrameBytes;
    const size_t outputBytes = frames * static_cast<size_t>(session->channels) * 2;
    const size_t oldSize = session->pcmPending.size();
    session->pcmPending.resize(oldSize + outputBytes);

    const uint8_t* input = session->incompleteInput.data();
    uint8_t* output = session->pcmPending.data() + oldSize;
    for (size_t frame = 0; frame < frames; ++frame) {
        for (int channel = 0; channel < session->channels; ++channel) {
            const size_t inputOffset =
                frame * session->inputFrameBytes +
                static_cast<size_t>(channel) * session->inputBytesPerSample;
            const int16_t sample = toPcm16(input + inputOffset, session->inputBytesPerSample);
            const uint16_t encoded = static_cast<uint16_t>(sample);
            *output++ = static_cast<uint8_t>(encoded & 0xff);
            *output++ = static_cast<uint8_t>((encoded >> 8) & 0xff);
        }
    }

    session->incompleteInput.erase(session->incompleteInput.begin(),
                                   session->incompleteInput.begin() + static_cast<std::ptrdiff_t>(usable));

    while (session->pcmPending.size() >= session->outputChunkBytes) {
        deliverPcm(session, session->pcmPending.data(), session->outputChunkBytes);
        session->pcmPending.erase(session->pcmPending.begin(),
                                  session->pcmPending.begin() +
                                      static_cast<std::ptrdiff_t>(session->outputChunkBytes));
    }
}

void stopSession(std::unique_ptr<Session> session, JNIEnv* env) {
    if (!session) return;

    // Keep servicing libusb events while libuac cancels its in-flight ISO
    // transfers; otherwise uac_stream_handle::stop() would wait forever.
    if (session->streamHandle) {
        try {
            session->streamHandle->stop();
        } catch (const std::exception& e) {
            LOGW("Error stopping UAC stream: %s", e.what());
        } catch (...) {
            LOGW("Unknown error stopping UAC stream");
        }
        session->streamHandle.reset();
    }

    session->eventRunning.store(false);
    if (session->eventThread.joinable()) session->eventThread.join();

    if (session->deviceHandle) {
        try {
            session->deviceHandle->close();
        } catch (...) {
            LOGW("Error closing UAC USB device");
        }
        session->deviceHandle.reset();
    }

    session->context.reset();
    if (session->usbContext) {
        libusb_exit(session->usbContext);
        session->usbContext = nullptr;
    }

    if (session->callback && env) {
        env->DeleteGlobalRef(session->callback);
        session->callback = nullptr;
    }
}

std::unique_ptr<const uac::uac_audio_config_uncompressed> selectPcmConfig(
        const uac::uac_stream_if& stream, int& chosenChannels, int& chosenRate) {
    const std::vector<int> rates = {
        48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000
    };
    const std::vector<int> channelCounts = {2, 1};

    for (int rate : rates) {
        for (int channels : channelCounts) {
            auto config = stream.query_config_uncompressed(
                uac::UAC_FORMAT_DATA_PCM,
                static_cast<uint8_t>(channels),
                static_cast<uint32_t>(rate));
            if (!config) continue;

            // Convert 16/24/32-bit PCM to the 16-bit format used by Android's
            // AudioTrack and Camora's existing AAC encoder.
            if (config->bBitResolution < 16 || config->bBitResolution > 32 ||
                config->bSubframeSize < 2 || config->bSubframeSize > 4 ||
                config->bChannelCount != channels) {
                continue;
            }

            chosenChannels = channels;
            chosenRate = rate;
            return config;
        }
    }
    return nullptr;
}

void startEventLoop(Session* session) {
    session->eventRunning.store(true);
    session->eventThread = std::thread([session]() {
        while (session->eventRunning.load()) {
            timeval timeout{};
            timeout.tv_usec = 10000;
            const int result = libusb_handle_events_timeout_completed(
                session->usbContext, &timeout, nullptr);
            if (result < 0 && result != LIBUSB_ERROR_INTERRUPTED) {
                // Do not terminate this thread here: libuac needs the event
                // pump to complete cancelled transfers during shutdown.
                LOGW("libusb event pump returned %s", libusb_error_name(result));
                std::this_thread::sleep_for(std::chrono::milliseconds(10));
            }
        }
    });
}

} // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_app_ipcamhub_core_NativeUacBridge_nativeStart(
        JNIEnv* env, jobject /* bridge */, jint fileDescriptor, jobject callback) {
    std::lock_guard<std::mutex> guard(gSessionMutex);
    if (gSession) {
        LOGW("A USB audio session is already running");
        return nullptr;
    }
    if (fileDescriptor < 0 || callback == nullptr) {
        LOGE("Invalid USB file descriptor or audio callback");
        return nullptr;
    }

    auto session = std::make_unique<Session>();
    try {
        if (env->GetJavaVM(&session->vm) != JNI_OK) {
            throw std::runtime_error("Unable to obtain JavaVM");
        }

        session->callback = env->NewGlobalRef(callback);
        if (!session->callback) throw std::runtime_error("Unable to retain audio callback");
        jclass callbackClass = env->GetObjectClass(callback);
        if (!callbackClass) throw std::runtime_error("Unable to inspect audio callback");
        session->onPcm = env->GetMethodID(callbackClass, "onPcm", "([BII)V");
        env->DeleteLocalRef(callbackClass);
        if (!session->onPcm) throw std::runtime_error("NativeUacCallback.onPcm method was not found");

        // Android restricts USB enumeration to devices for which the app has
        // a UsbDeviceConnection. Disable global discovery and wrap that exact
        // already-authorised file descriptor instead.
        int result = libusb_set_option(nullptr, LIBUSB_OPTION_NO_DEVICE_DISCOVERY);
        if (result != LIBUSB_SUCCESS) {
            throw std::runtime_error(std::string("libusb no-device-discovery option failed: ") +
                                     libusb_error_name(result));
        }
        result = libusb_init(&session->usbContext);
        if (result != LIBUSB_SUCCESS) {
            throw std::runtime_error(std::string("libusb_init failed: ") + libusb_error_name(result));
        }

        session->context = uac::uac_context::create(session->usbContext);
        session->deviceHandle = session->context->wrap(static_cast<int>(fileDescriptor));
        if (!session->deviceHandle) throw std::runtime_error("libuac could not wrap the USB connection");

        auto device = session->deviceHandle->get_device();
        if (!device) throw std::runtime_error("libuac could not inspect the USB audio device");

        auto routes = device->query_audio_routes(
            uac::UAC_TERMINAL_EXTERNAL_UNDEFINED,
            uac::UAC_TERMINAL_USB_STREAMING);
        if (routes.empty()) {
            throw std::runtime_error("No UAC capture route (external input -> USB streaming) was found");
        }

        const auto& streamInterface = device->get_stream_interface(routes.front().get());
        int channels = 0;
        int rate = 0;
        auto config = selectPcmConfig(streamInterface, channels, rate);
        if (!config) {
            throw std::runtime_error("No supported 16/24/32-bit USB PCM format was found");
        }

        session->sampleRate = rate;
        session->channels = channels;
        session->inputBytesPerSample = config->bSubframeSize;
        session->inputBits = config->bBitResolution;
        session->inputFrameBytes =
            static_cast<size_t>(session->inputBytesPerSample) * static_cast<size_t>(channels);
        session->outputChunkBytes =
            static_cast<size_t>(rate) * static_cast<size_t>(channels) * 2 / 50;

        LOGI("USB UAC input %04x:%04x, %d Hz, %d channel(s), %d-bit in %d-byte subframes",
             device->get_vid(), device->get_pid(), rate, channels,
             session->inputBits, session->inputBytesPerSample);

        // Start the event pump before submitting transfers so even a partial
        // failure can be cleaned up without deadlocking in libuac::stop().
        startEventLoop(session.get());
        Session* rawSession = session.get();
        session->streamHandle = session->deviceHandle->start_streaming(
            streamInterface, *config,
            [rawSession](uint8_t* data, uint size) {
                onUsbPcm(rawSession, data, size);
            });

        if (!session->streamHandle) throw std::runtime_error("libuac did not start USB audio streaming");

        jint values[2] = {static_cast<jint>(rate), static_cast<jint>(channels)};
        jintArray resultArray = env->NewIntArray(2);
        if (!resultArray) throw std::runtime_error("Could not allocate USB audio format result");
        env->SetIntArrayRegion(resultArray, 0, 2, values);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(resultArray);
            throw std::runtime_error("Could not return USB audio format");
        }

        gSession = std::move(session);
        LOGI("USB Audio Class isochronous stream started");
        return resultArray;
    } catch (const std::exception& e) {
        LOGE("USB audio loopback startup failed: %s", e.what());
    } catch (...) {
        LOGE("USB audio loopback startup failed with an unknown error");
    }

    stopSession(std::move(session), env);
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_app_ipcamhub_core_NativeUacBridge_nativeStop(
        JNIEnv* env, jobject /* bridge */) {
    std::unique_ptr<Session> session;
    {
        std::lock_guard<std::mutex> guard(gSessionMutex);
        session = std::move(gSession);
    }
    stopSession(std::move(session), env);
}
