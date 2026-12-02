#ifdef _WIN32

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <jni.h>
#include <windows.h>
#ifdef interface
#undef interface
#endif

#include <lusb0_usb.h>
#include <libusb.h>

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace {

constexpr uint16_t APPLE_VID = 0x05AC;
constexpr uint8_t USB_CLASS_VENDOR = 0xFF;
constexpr uint8_t SUBCLASS_USBMUX = 0xFE;
constexpr uint8_t SUBCLASS_QUICKTIME = 0x2A;
constexpr size_t USB_READ_CHUNK_SIZE = 65536;
constexpr uint32_t MAX_FRAME_BYTES = 16 * 1024 * 1024;

std::once_flag g_dllLoadOnce;

void loadSiblingDll(HMODULE selfModule, const wchar_t* dllName) {
    wchar_t modulePath[MAX_PATH] = {0};
    DWORD len = GetModuleFileNameW(selfModule, modulePath, MAX_PATH);
    if (len == 0 || len >= MAX_PATH) {
        LoadLibraryW(dllName);
        return;
    }
    std::wstring dir(modulePath, len);
    size_t pos = dir.find_last_of(L"\\/");
    if (pos != std::wstring::npos) {
        std::wstring full = dir.substr(0, pos + 1) + dllName;
        if (LoadLibraryW(full.c_str()) != nullptr) {
            return;
        }
    }
    LoadLibraryW(dllName);
}

void ensureUsbDllsLoaded() {
    std::call_once(g_dllLoadOnce, []() {
        HMODULE self = nullptr;
        if (GetModuleHandleExW(
                GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                reinterpret_cast<LPCWSTR>(&ensureUsbDllsLoaded),
                &self)) {
            loadSiblingDll(self, L"libusb0.dll");
            loadSiblingDll(self, L"libusb-1.0.dll");
        }
        usb_init();
    });
}

std::string trimNulls(std::string s) {
    while (!s.empty() && s.back() == '\0') {
        s.pop_back();
    }
    return s;
}

bool serialMatches(const std::string& candidate, const std::string& target) {
    std::string a = trimNulls(candidate);
    std::string b = trimNulls(target);
    if (b.empty()) {
        return !a.empty();
    }
    return a == b;
}

struct AppleUsbCandidate {
    std::string serial;
    std::string productName;
    int vendorId = 0;
    int productId = 0;
    std::string backend; // "libusb0", "usbdk", "apple_driver"
    int muxConfigValue = -1;
    int qtConfigValue = -1;
    int qtInterfaceNumber = -1;
    int inEndpoint = -1;
    int outEndpoint = -1;
    bool canOpen = false;
    std::string statusNote;
};

void inspectLibusb0Configs(
    struct usb_device* dev,
    int& outMuxCfg,
    int& outQtCfg,
    int& outQtIface,
    int& outInEp,
    int& outOutEp
) {
    outMuxCfg = -1;
    outQtCfg = -1;
    outQtIface = -1;
    outInEp = -1;
    outOutEp = -1;

    if (!dev || !dev->config) return;

    for (uint8_t c = 0; c < dev->descriptor.bNumConfigurations; ++c) {
        const auto& cfg = dev->config[c];
        bool hasMux = false;
        bool hasQt = false;
        int qtIface = -1;
        int inEp = -1;
        int outEp = -1;

        for (uint8_t i = 0; i < cfg.bNumInterfaces; ++i) {
            const auto& iface = cfg.interface[i];
            for (int a = 0; a < iface.num_altsetting; ++a) {
                const auto& alt = iface.altsetting[a];
                if (alt.bInterfaceClass == USB_CLASS_VENDOR && alt.bInterfaceSubClass == SUBCLASS_USBMUX) {
                    hasMux = true;
                }
                if (alt.bInterfaceClass == USB_CLASS_VENDOR && alt.bInterfaceSubClass == SUBCLASS_QUICKTIME) {
                    hasQt = true;
                    qtIface = alt.bInterfaceNumber;
                    for (uint8_t e = 0; e < alt.bNumEndpoints; ++e) {
                        const auto& ep = alt.endpoint[e];
                        if ((ep.bmAttributes & 0x03) == USB_ENDPOINT_TYPE_BULK) {
                            if ((ep.bEndpointAddress & USB_ENDPOINT_DIR_MASK) == USB_ENDPOINT_IN) {
                                inEp = ep.bEndpointAddress;
                            } else {
                                outEp = ep.bEndpointAddress;
                            }
                        }
                    }
                }
            }
        }

        if (hasMux && !hasQt && outMuxCfg == -1) {
            outMuxCfg = cfg.bConfigurationValue;
        }
        if (hasQt && outQtCfg == -1) {
            outQtCfg = cfg.bConfigurationValue;
            outQtIface = qtIface;
            outInEp = inEp;
            outOutEp = outEp;
        }
    }
}

void inspectLibusb1Configs(
    libusb_device* dev,
    const libusb_device_descriptor& desc,
    int& outMuxCfg,
    int& outQtCfg,
    int& outQtIface,
    int& outInEp,
    int& outOutEp
) {
    outMuxCfg = -1;
    outQtCfg = -1;
    outQtIface = -1;
    outInEp = -1;
    outOutEp = -1;

    for (uint8_t c = 0; c < desc.bNumConfigurations; ++c) {
        libusb_config_descriptor* cfg = nullptr;
        if (libusb_get_config_descriptor(dev, c, &cfg) != LIBUSB_SUCCESS || !cfg) {
            continue;
        }
        bool hasMux = false;
        bool hasQt = false;
        int qtIface = -1;
        int inEp = -1;
        int outEp = -1;

        for (uint8_t i = 0; i < cfg->bNumInterfaces; ++i) {
            const auto& iface = cfg->interface[i];
            for (int a = 0; a < iface.num_altsetting; ++a) {
                const auto& alt = iface.altsetting[a];
                if (alt.bInterfaceClass == USB_CLASS_VENDOR && alt.bInterfaceSubClass == SUBCLASS_USBMUX) {
                    hasMux = true;
                }
                if (alt.bInterfaceClass == USB_CLASS_VENDOR && alt.bInterfaceSubClass == SUBCLASS_QUICKTIME) {
                    hasQt = true;
                    qtIface = alt.bInterfaceNumber;
                    for (uint8_t e = 0; e < alt.bNumEndpoints; ++e) {
                        const auto& ep = alt.endpoint[e];
                        if ((ep.bmAttributes & LIBUSB_TRANSFER_TYPE_MASK) == LIBUSB_TRANSFER_TYPE_BULK) {
                            if ((ep.bEndpointAddress & LIBUSB_ENDPOINT_DIR_MASK) == LIBUSB_ENDPOINT_IN) {
                                inEp = ep.bEndpointAddress;
                            } else {
                                outEp = ep.bEndpointAddress;
                            }
                        }
                    }
                }
            }
        }

        if (hasMux && !hasQt && outMuxCfg == -1) {
            outMuxCfg = cfg->bConfigurationValue;
        }
        if (hasQt && outQtCfg == -1) {
            outQtCfg = cfg->bConfigurationValue;
            outQtIface = qtIface;
            outInEp = inEp;
            outOutEp = outEp;
        }
        libusb_free_config_descriptor(cfg);
    }
}

std::vector<AppleUsbCandidate> enumerateAppleDevices() {
    ensureUsbDllsLoaded();
    std::vector<AppleUsbCandidate> results;

    // 1. Enumerate via libusb0 (libusb-win32: supports usb_set_configuration cleanly on Windows).
    usb_find_busses();
    usb_find_devices();
    for (struct usb_bus* bus = usb_get_busses(); bus != nullptr; bus = bus->next) {
        for (struct usb_device* dev = bus->devices; dev != nullptr; dev = dev->next) {
            if (dev->descriptor.idVendor != APPLE_VID) continue;

            AppleUsbCandidate cand;
            cand.vendorId = dev->descriptor.idVendor;
            cand.productId = dev->descriptor.idProduct;
            cand.backend = "libusb0";
            inspectLibusb0Configs(
                dev, cand.muxConfigValue, cand.qtConfigValue,
                cand.qtInterfaceNumber, cand.inEndpoint, cand.outEndpoint
            );

            usb_dev_handle* handle = usb_open(dev);
            if (handle) {
                char buf[256] = {0};
                if (dev->descriptor.iSerialNumber > 0) {
                    int n = usb_get_string_simple(handle, dev->descriptor.iSerialNumber, buf, sizeof(buf) - 1);
                    if (n > 0) cand.serial = trimNulls(std::string(buf, n));
                }
                std::memset(buf, 0, sizeof(buf));
                if (dev->descriptor.iProduct > 0) {
                    int n = usb_get_string_simple(handle, dev->descriptor.iProduct, buf, sizeof(buf) - 1);
                    if (n > 0) cand.productName = trimNulls(std::string(buf, n));
                }
                cand.canOpen = true;
                cand.statusNote = (cand.qtConfigValue != -1)
                    ? "libusb-win32 ready (QuickTime USB config active)"
                    : "libusb-win32 ready (awaiting QT activation)";
                usb_close(handle);
            } else {
                cand.statusNote = std::string("libusb0 usb_open failed: ") + usb_strerror();
            }

            if (cand.productName.empty()) {
                cand.productName = "Apple iOS Device";
            }
            if (cand.serial.empty()) {
                cand.serial = "APPLE-" + std::to_string(cand.productId);
            }
            results.push_back(std::move(cand));
        }
    }

    // 2. Enumerate via libusb-1.0 so devices still bound to Apple's default driver show up in UI diagnostics.
    libusb_context* ctx = nullptr;
    if (libusb_init(&ctx) == LIBUSB_SUCCESS && ctx) {
        libusb_device** list = nullptr;
        ssize_t count = libusb_get_device_list(ctx, &list);
        for (ssize_t i = 0; i < count; ++i) {
            libusb_device* dev = list[i];
            libusb_device_descriptor desc{};
            if (libusb_get_device_descriptor(dev, &desc) != LIBUSB_SUCCESS) continue;
            if (desc.idVendor != APPLE_VID) continue;

            int muxCfg = -1, qtCfg = -1, qtIface = -1, inEp = -1, outEp = -1;
            inspectLibusb1Configs(dev, desc, muxCfg, qtCfg, qtIface, inEp, outEp);

            std::string serial;
            std::string productName;
            libusb_device_handle* handle = nullptr;
            int openRc = libusb_open(dev, &handle);
            if (openRc == LIBUSB_SUCCESS && handle) {
                unsigned char strBuf[256] = {0};
                if (desc.iSerialNumber > 0) {
                    int n = libusb_get_string_descriptor_ascii(handle, desc.iSerialNumber, strBuf, sizeof(strBuf) - 1);
                    if (n > 0) serial = trimNulls(std::string(reinterpret_cast<char*>(strBuf), n));
                }
                std::memset(strBuf, 0, sizeof(strBuf));
                if (desc.iProduct > 0) {
                    int n = libusb_get_string_descriptor_ascii(handle, desc.iProduct, strBuf, sizeof(strBuf) - 1);
                    if (n > 0) productName = trimNulls(std::string(reinterpret_cast<char*>(strBuf), n));
                }
                libusb_close(handle);
            }

            if (productName.empty()) productName = "Apple iOS Device";
            std::string effectiveSerial = serial.empty() ? ("APPLE-" + std::to_string(desc.idProduct)) : serial;

            bool alreadyListed = std::any_of(results.begin(), results.end(), [&](const AppleUsbCandidate& c) {
                return c.vendorId == desc.idVendor &&
                    c.productId == desc.idProduct &&
                    (serialMatches(c.serial, effectiveSerial) || c.serial.rfind("APPLE-", 0) == 0 || effectiveSerial.rfind("APPLE-", 0) == 0);
            });
            if (alreadyListed) continue;

            AppleUsbCandidate cand;
            cand.serial = effectiveSerial;
            cand.productName = productName;
            cand.vendorId = desc.idVendor;
            cand.productId = desc.idProduct;
            cand.muxConfigValue = muxCfg;
            cand.qtConfigValue = qtCfg;
            cand.qtInterfaceNumber = qtIface;
            cand.inEndpoint = inEp;
            cand.outEndpoint = outEp;
            cand.canOpen = false;
            cand.backend = "apple_driver";
            if (openRc == LIBUSB_ERROR_NOT_SUPPORTED || openRc == LIBUSB_ERROR_ACCESS) {
                cand.statusNote = "Windows is using the default Apple/MTP driver. Use Personal Hotspot over USB, or bind libusb-win32 via Zadig for direct QuickTime USB.";
            } else {
                cand.statusNote = std::string("Detected via Windows USB hub (") + libusb_error_name(openRc) + ")";
            }
            results.push_back(std::move(cand));
        }
        if (list) libusb_free_device_list(list, 1);
        libusb_exit(ctx);
    }

    return results;
}

usb_dev_handle* openLibusb0BySerial(
    const std::string& targetSerial,
    struct usb_device** outDev
) {
    usb_find_busses();
    usb_find_devices();
    for (struct usb_bus* bus = usb_get_busses(); bus != nullptr; bus = bus->next) {
        for (struct usb_device* dev = bus->devices; dev != nullptr; dev = dev->next) {
            if (dev->descriptor.idVendor != APPLE_VID) continue;
            usb_dev_handle* handle = usb_open(dev);
            if (!handle) continue;
            char buf[256] = {0};
            std::string ser;
            if (dev->descriptor.iSerialNumber > 0) {
                int n = usb_get_string_simple(handle, dev->descriptor.iSerialNumber, buf, sizeof(buf) - 1);
                if (n > 0) ser = trimNulls(std::string(buf, n));
            }
            if (serialMatches(ser, targetSerial) || targetSerial.rfind("APPLE-", 0) == 0) {
                if (outDev) *outDev = dev;
                return handle;
            }
            usb_close(handle);
        }
    }
    return nullptr;
}

struct UsbStreamSession {
    usb_dev_handle* handle = nullptr;
    int qtConfig = -1;
    int muxConfig = -1;
    int ifaceNumber = -1;
    int inEp = -1;
    int outEp = -1;
    bool closed = false;
    std::string lastError;
    std::vector<uint8_t> rxBuffer;
    size_t rxReadPos = 0;
    uint8_t chunk[USB_READ_CHUNK_SIZE];
};

void compactRxBuffer(UsbStreamSession* s) {
    if (s->rxReadPos == 0) return;
    size_t remaining = s->rxBuffer.size() - s->rxReadPos;
    if (remaining > 0) {
        std::memmove(s->rxBuffer.data(), s->rxBuffer.data() + s->rxReadPos, remaining);
    }
    s->rxBuffer.resize(remaining);
    s->rxReadPos = 0;
}

// Returns 1 on success, 0 on clean timeout before frame start, -1 on error/EOF.
int ensureBufferedBytes(UsbStreamSession* s, size_t needed, int timeoutMs, bool allowCleanTimeout) {
    while ((s->rxBuffer.size() - s->rxReadPos) < needed) {
        if (s->closed) return -1;
        int n = usb_bulk_read(
            s->handle,
            s->inEp,
            reinterpret_cast<char*>(s->chunk),
            static_cast<int>(USB_READ_CHUNK_SIZE),
            timeoutMs
        );
        if (n > 0) {
            if (s->rxReadPos > 4096) {
                compactRxBuffer(s);
            }
            s->rxBuffer.insert(s->rxBuffer.end(), s->chunk, s->chunk + n);
            continue;
        }
        // libusb-win32 returns -116 (ETIMEDOUT) on timeout, 0 if zero-length packet.
        if (n == -116 || n == -ETIMEDOUT || n == 0) {
            if (allowCleanTimeout && s->rxBuffer.size() == s->rxReadPos) {
                return 0;
            }
            if (allowCleanTimeout) {
                // Mid-packet timeout: give the device additional bounded attempts before failing.
                allowCleanTimeout = false;
                continue;
            }
            s->lastError = "USB bulk read timed out mid-frame";
            return -1;
        }
        s->lastError = std::string("usb_bulk_read error (rc=") + std::to_string(n) + "): " + usb_strerror();
        return -1;
    }
    return 1;
}

} // namespace

extern "C" {

JNIEXPORT jobjectArray JNICALL
Java_dev_imirror_desktop_usb_NativeUsbBridge_nativeListAppleDevices(JNIEnv* env, jobject /*thiz*/) {
    jclass cls = env->FindClass("dev/imirror/desktop/usb/NativeUsbDevice");
    if (!cls) return nullptr;

    jmethodID ctor = env->GetMethodID(
        cls,
        "<init>",
        "(Ljava/lang/String;Ljava/lang/String;IILjava/lang/String;IIZLjava/lang/String;)V"
    );
    if (!ctor) return nullptr;

    auto devices = enumerateAppleDevices();
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(devices.size()), cls, nullptr);
    if (!arr) return nullptr;

    for (size_t i = 0; i < devices.size(); ++i) {
        const auto& d = devices[i];
        jstring jSerial = env->NewStringUTF(d.serial.c_str());
        jstring jProd = env->NewStringUTF(d.productName.c_str());
        jstring jBackend = env->NewStringUTF(d.backend.c_str());
        jstring jNote = env->NewStringUTF(d.statusNote.c_str());

        jobject item = env->NewObject(
            cls, ctor,
            jSerial, jProd,
            static_cast<jint>(d.vendorId), static_cast<jint>(d.productId),
            jBackend,
            static_cast<jint>(d.qtConfigValue),
            static_cast<jint>(d.muxConfigValue),
            static_cast<jboolean>(d.canOpen ? JNI_TRUE : JNI_FALSE),
            jNote
        );
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), item);

        env->DeleteLocalRef(jSerial);
        env->DeleteLocalRef(jProd);
        env->DeleteLocalRef(jBackend);
        env->DeleteLocalRef(jNote);
        env->DeleteLocalRef(item);
    }
    return arr;
}

JNIEXPORT jint JNICALL
Java_dev_imirror_desktop_usb_NativeUsbBridge_nativeEnableQtConfig(JNIEnv* env, jobject /*thiz*/, jstring jSerial) {
    ensureUsbDllsLoaded();
    const char* raw = jSerial ? env->GetStringUTFChars(jSerial, nullptr) : "";
    std::string targetSerial(raw ? raw : "");
    if (jSerial && raw) env->ReleaseStringUTFChars(jSerial, raw);

    struct usb_device* dev = nullptr;
    usb_dev_handle* handle = openLibusb0BySerial(targetSerial, &dev);
    if (!handle) {
        return -1; // Not accessible via libusb0
    }

    int muxCfg = -1, qtCfg = -1, qtIface = -1, inEp = -1, outEp = -1;
    inspectLibusb0Configs(dev, muxCfg, qtCfg, qtIface, inEp, outEp);
    if (qtCfg != -1) {
        usb_close(handle);
        return 1; // Already activated
    }

    // Send Apple vendor control command (bmRequestType=0x40, bRequest=0x52, wValue=0x00, wIndex=0x02)
    // to expose the hidden QuickTime USB configuration (subclass 0x2A).
    int rc = usb_control_msg(handle, 0x40, 0x52, 0x00, 0x02, nullptr, 0, 2000);
    usb_close(handle);
    // Device typically resets immediately on success, so treat rc == 0 or disconnect (-5/-116) as triggered.
    return (rc >= 0 || rc == -5 || rc == -116) ? 0 : rc;
}

JNIEXPORT jint JNICALL
Java_dev_imirror_desktop_usb_NativeUsbBridge_nativeDisableQtConfig(JNIEnv* env, jobject /*thiz*/, jstring jSerial) {
    ensureUsbDllsLoaded();
    const char* raw = jSerial ? env->GetStringUTFChars(jSerial, nullptr) : "";
    std::string targetSerial(raw ? raw : "");
    if (jSerial && raw) env->ReleaseStringUTFChars(jSerial, raw);

    struct usb_device* dev = nullptr;
    usb_dev_handle* handle = openLibusb0BySerial(targetSerial, &dev);
    if (!handle) return -1;

    int muxCfg = -1, qtCfg = -1, qtIface = -1, inEp = -1, outEp = -1;
    inspectLibusb0Configs(dev, muxCfg, qtCfg, qtIface, inEp, outEp);
    int rc = usb_control_msg(handle, 0x40, 0x52, 0x00, 0x00, nullptr, 0, 1500);
    if (muxCfg != -1) {
        usb_set_configuration(handle, muxCfg);
    }
    usb_close(handle);
    return rc;
}

JNIEXPORT jlong JNICALL
Java_dev_imirror_desktop_usb_NativeUsbBridge_nativeOpenQtSession(
    JNIEnv* env, jobject /*thiz*/, jstring jSerial, jobjectArray jOutError
) {
    ensureUsbDllsLoaded();
    auto setErr = [&](const std::string& msg) {
        if (jOutError && env->GetArrayLength(jOutError) > 0) {
            jstring s = env->NewStringUTF(msg.c_str());
            env->SetObjectArrayElement(jOutError, 0, s);
            env->DeleteLocalRef(s);
        }
    };

    const char* raw = jSerial ? env->GetStringUTFChars(jSerial, nullptr) : "";
    std::string targetSerial(raw ? raw : "");
    if (jSerial && raw) env->ReleaseStringUTFChars(jSerial, raw);

    struct usb_device* dev = nullptr;
    usb_dev_handle* handle = openLibusb0BySerial(targetSerial, &dev);
    if (!handle || !dev) {
        setErr("Could not open iPhone via libusb-win32. Bind libusb-win32 to Apple Mobile Device USB Composite Device using Zadig.");
        return 0;
    }

    int muxCfg = -1, qtCfg = -1, qtIface = -1, inEp = -1, outEp = -1;
    inspectLibusb0Configs(dev, muxCfg, qtCfg, qtIface, inEp, outEp);
    if (qtCfg == -1 || qtIface == -1 || inEp == -1 || outEp == -1) {
        usb_close(handle);
        setErr("QuickTime USB configuration (subclass 0x2A) is not active on this device yet.");
        return 0;
    }

    int rc = usb_set_configuration(handle, qtCfg);
    if (rc < 0) {
        std::string err = std::string("usb_set_configuration(") + std::to_string(qtCfg) + ") failed (rc=" + std::to_string(rc) + "): " + usb_strerror();
        usb_close(handle);
        setErr(err);
        return 0;
    }

    rc = usb_claim_interface(handle, qtIface);
    if (rc < 0) {
        std::string err = std::string("usb_claim_interface(") + std::to_string(qtIface) + ") failed (rc=" + std::to_string(rc) + "): " + usb_strerror();
        usb_close(handle);
        setErr(err);
        return 0;
    }

    usb_clear_halt(handle, static_cast<unsigned int>(inEp));
    usb_clear_halt(handle, static_cast<unsigned int>(outEp));

    auto* session = new UsbStreamSession();
    session->handle = handle;
    session->qtConfig = qtCfg;
    session->muxConfig = muxCfg;
    session->ifaceNumber = qtIface;
    session->inEp = inEp;
    session->outEp = outEp;
    session->rxBuffer.reserve(USB_READ_CHUNK_SIZE * 2);
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jbyteArray JNICALL
Java_dev_imirror_desktop_usb_NativeUsbBridge_nativeReadFramePacket(
    JNIEnv* env, jobject /*thiz*/, jlong sessionPtr, jint timeoutMs, jintArray jStatusOut
) {
    auto* session = reinterpret_cast<UsbStreamSession*>(sessionPtr);
    auto setStatus = [&](int status) {
        if (jStatusOut && env->GetArrayLength(jStatusOut) > 0) {
            jint v = status;
            env->SetIntArrayRegion(jStatusOut, 0, 1, &v);
        }
    };

    if (!session || session->closed || !session->handle) {
        setStatus(-1);
        return nullptr;
    }

    int rc = ensureBufferedBytes(session, 4, timeoutMs, true);
    if (rc == 0) {
        setStatus(1); // clean timeout, caller should loop
        return nullptr;
    }
    if (rc < 0) {
        setStatus(-2); // disconnect / read error
        return nullptr;
    }

    const uint8_t* hdr = session->rxBuffer.data() + session->rxReadPos;
    uint32_t totalLen = static_cast<uint32_t>(hdr[0]) |
                        (static_cast<uint32_t>(hdr[1]) << 8) |
                        (static_cast<uint32_t>(hdr[2]) << 16) |
                        (static_cast<uint32_t>(hdr[3]) << 24);
    if (totalLen < 4 || totalLen > MAX_FRAME_BYTES) {
        session->lastError = "Invalid QuickTime frame length: " + std::to_string(totalLen);
        setStatus(-3);
        return nullptr;
    }

    int payloadTimeout = (timeoutMs > 2000) ? timeoutMs : 2000;
    rc = ensureBufferedBytes(session, totalLen, payloadTimeout, false);
    if (rc <= 0) {
        setStatus(-2);
        return nullptr;
    }

    uint32_t payloadLen = totalLen - 4;
    jbyteArray out = env->NewByteArray(static_cast<jsize>(payloadLen));
    if (!out) {
        setStatus(-4);
        return nullptr;
    }
    if (payloadLen > 0) {
        env->SetByteArrayRegion(
            out,
            0,
            static_cast<jsize>(payloadLen),
            reinterpret_cast<const jbyte*>(session->rxBuffer.data() + session->rxReadPos + 4)
        );
    }
    session->rxReadPos += totalLen;
    if (session->rxReadPos == session->rxBuffer.size()) {
        session->rxBuffer.clear();
        session->rxReadPos = 0;
    }
    setStatus(0);
    return out;
}

JNIEXPORT jint JNICALL
Java_dev_imirror_desktop_usb_NativeUsbBridge_nativeWritePacket(
    JNIEnv* env, jobject /*thiz*/, jlong sessionPtr, jbyteArray jData, jint timeoutMs
) {
    auto* session = reinterpret_cast<UsbStreamSession*>(sessionPtr);
    if (!session || session->closed || !session->handle || !jData) return -1;

    jsize len = env->GetArrayLength(jData);
    if (len <= 0) return 0;

    jbyte* ptr = env->GetByteArrayElements(jData, nullptr);
    int written = usb_bulk_write(
        session->handle,
        session->outEp,
        reinterpret_cast<char*>(ptr),
        static_cast<int>(len),
        timeoutMs
    );
    env->ReleaseByteArrayElements(jData, ptr, JNI_ABORT);
    return written;
}

JNIEXPORT jstring JNICALL
Java_dev_imirror_desktop_usb_NativeUsbBridge_nativeGetLastError(JNIEnv* env, jobject /*thiz*/, jlong sessionPtr) {
    auto* session = reinterpret_cast<UsbStreamSession*>(sessionPtr);
    if (!session) return env->NewStringUTF("");
    return env->NewStringUTF(session->lastError.c_str());
}

JNIEXPORT void JNICALL
Java_dev_imirror_desktop_usb_NativeUsbBridge_nativeCloseSession(JNIEnv* /*env*/, jobject /*thiz*/, jlong sessionPtr) {
    auto* session = reinterpret_cast<UsbStreamSession*>(sessionPtr);
    if (!session) return;
    session->closed = true;
    if (session->handle) {
        if (session->ifaceNumber >= 0) {
            usb_release_interface(session->handle, session->ifaceNumber);
        }
        usb_control_msg(session->handle, 0x40, 0x52, 0x00, 0x00, nullptr, 0, 1000);
        if (session->muxConfig >= 0) {
            usb_set_configuration(session->handle, session->muxConfig);
        }
        usb_close(session->handle);
        session->handle = nullptr;
    }
    delete session;
}

} // extern "C"

#endif // _WIN32
