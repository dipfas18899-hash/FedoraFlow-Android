#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <jni.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <vulkan/vulkan.h>

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <fstream>
#include <map>
#include <sstream>
#include <string>
#include <string_view>
#include <unistd.h>
#include <vector>

#ifndef VK_API_VERSION_MAJOR
#define VK_API_VERSION_MAJOR(version) (((uint32_t)(version) >> 22U) & 0x7FU)
#endif
#ifndef VK_API_VERSION_MINOR
#define VK_API_VERSION_MINOR(version) (((uint32_t)(version) >> 12U) & 0x3FFU)
#endif
#ifndef VK_API_VERSION_PATCH
#define VK_API_VERSION_PATCH(version) ((uint32_t)(version) & 0xFFFU)
#endif

namespace {

constexpr const char* kLogTag = "FedoraFlowProfiler";
constexpr int kMaxCpuCount = 256;
constexpr uint32_t kMaxVulkanExtensions = 512;

// Known Khronos/PCI vendor IDs for mobile ARM64 GPUs.
constexpr uint32_t kVendorQualcomm = 0x5143U;
constexpr uint32_t kVendorArm = 0x13B5U;
constexpr uint32_t kVendorPowerVr = 0x1010U;
constexpr uint32_t kVendorAmd = 0x1002U;
constexpr uint32_t kVendorSamsung = 0x144DU;

std::string jsonEscape(std::string_view input) {
    std::string out;
    out.reserve(input.size() + 8);
    for (unsigned char ch : input) {
        switch (ch) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (ch < 0x20) {
                    char buf[7];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", ch);
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(ch));
                }
                break;
        }
    }
    return out;
}

std::string jsonQuoted(std::string_view value) {
    std::string out;
    out.reserve(value.size() + 2);
    out.push_back('"');
    out += jsonEscape(value);
    out.push_back('"');
    return out;
}

std::string trim(std::string_view sv) {
    while (!sv.empty() && std::isspace(static_cast<unsigned char>(sv.front()))) {
        sv.remove_prefix(1);
    }
    while (!sv.empty() && std::isspace(static_cast<unsigned char>(sv.back()))) {
        sv.remove_suffix(1);
    }
    return std::string(sv);
}

std::string readTextFile(const std::string& path) {
    std::ifstream file(path);
    if (!file.is_open()) {
        return {};
    }
    std::ostringstream ss;
    ss << file.rdbuf();
    return ss.str();
}

long long readLongFromFile(const std::string& path) {
    const std::string content = trim(readTextFile(path));
    if (content.empty()) {
        return -1;
    }
    char* end = nullptr;
    errno = 0;
    const long long val = std::strtoll(content.c_str(), &end, 10);
    if (errno != 0 || end == content.c_str()) {
        return -1;
    }
    return val;
}

std::string vendorIdToHint(uint32_t vendorId) {
    switch (vendorId) {
        case kVendorQualcomm: return "ADRENO";
        case kVendorArm: return "MALI";
        case kVendorPowerVr: return "POWERVR";
        case kVendorAmd:
        case kVendorSamsung: return "XCLIPSE";
        default: return "UNKNOWN";
    }
}

std::string safeGlString(GLenum name) {
    const GLubyte* raw = glGetString(name);
    if (raw == nullptr) {
        return {};
    }
    return reinterpret_cast<const char*>(raw);
}

std::string safeEglString(EGLDisplay display, EGLint name) {
    const char* raw = eglQueryString(display, name);
    return raw != nullptr ? std::string(raw) : std::string();
}

class JniStringGuard {
public:
    JniStringGuard(JNIEnv* env, jstring str) : env_(env), str_(str) {
        if (env_ != nullptr && str_ != nullptr) {
            chars_ = env_->GetStringUTFChars(str_, nullptr);
        }
    }

    ~JniStringGuard() {
        if (env_ != nullptr && str_ != nullptr && chars_ != nullptr) {
            env_->ReleaseStringUTFChars(str_, chars_);
        }
    }

    JniStringGuard(const JniStringGuard&) = delete;
    JniStringGuard& operator=(const JniStringGuard&) = delete;

    const char* c_str() const noexcept { return chars_; }

private:
    JNIEnv* env_;
    jstring str_;
    const char* chars_ = nullptr;
};

jstring toJString(JNIEnv* env, const std::string& utf8) {
    return env->NewStringUTF(utf8.c_str());
}

struct CoreFreqEntry {
    int index = 0;
    long long minFreqKhz = -1;
    long long maxFreqKhz = -1;
    std::string coreSiblings;
    std::string relatedCpus;
};

std::string buildCpuTopologyJson() {
    const std::string cpuInfo = readTextFile("/proc/cpuinfo");

    long configured = sysconf(_SC_NPROCESSORS_CONF);
    if (configured < 0) {
        configured = 0;
    }
    if (configured > kMaxCpuCount) {
        configured = kMaxCpuCount;
    }

    std::vector<CoreFreqEntry> cores;
    cores.reserve(static_cast<size_t>(configured > 0 ? configured : 8));

    // Probe sequential sysfs entries, stopping after missing slots past configured count.
    int maxScan = configured > 0 ? static_cast<int>(configured) : kMaxCpuCount;
    int consecutiveMisses = 0;
    for (int i = 0; i < maxScan; ++i) {
        const std::string base = "/sys/devices/system/cpu/cpu" + std::to_string(i);
        struct stat st{};
        if (stat(base.c_str(), &st) != 0 || !S_ISDIR(st.st_mode)) {
            ++consecutiveMisses;
            if (configured <= 0 && consecutiveMisses >= 4) {
                break;
            }
            continue;
        }
        consecutiveMisses = 0;

        CoreFreqEntry entry;
        entry.index = i;
        entry.minFreqKhz = readLongFromFile(base + "/cpufreq/cpuinfo_min_freq");
        if (entry.minFreqKhz <= 0) {
            entry.minFreqKhz = readLongFromFile(base + "/cpufreq/scaling_min_freq");
        }
        entry.maxFreqKhz = readLongFromFile(base + "/cpufreq/cpuinfo_max_freq");
        if (entry.maxFreqKhz <= 0) {
            entry.maxFreqKhz = readLongFromFile(base + "/cpufreq/scaling_max_freq");
        }
        entry.coreSiblings = trim(readTextFile(base + "/topology/core_siblings_list"));
        entry.relatedCpus = trim(readTextFile(base + "/cpufreq/related_cpus"));
        cores.push_back(std::move(entry));
    }

    // Group cores into clusters keyed by (minFreqKhz, maxFreqKhz).
    std::map<std::pair<long long, long long>, std::vector<int>> clusters;
    for (const auto& core : cores) {
        clusters[{core.minFreqKhz, core.maxFreqKhz}].push_back(core.index);
    }

    std::ostringstream out;
    out << "{";
    out << "\"cpuCountConfigured\":" << configured << ",";
    out << "\"rawCpuInfo\":" << jsonQuoted(cpuInfo) << ",";
    out << "\"cores\":[";
    for (size_t i = 0; i < cores.size(); ++i) {
        if (i > 0) out << ",";
        const auto& c = cores[i];
        out << "{"
            << "\"index\":" << c.index << ","
            << "\"minFreqKhz\":" << c.minFreqKhz << ","
            << "\"maxFreqKhz\":" << c.maxFreqKhz << ","
            << "\"coreSiblings\":" << jsonQuoted(c.coreSiblings) << ","
            << "\"relatedCpus\":" << jsonQuoted(c.relatedCpus)
            << "}";
    }
    out << "],\"clusters\":[";
    bool firstCluster = true;
    for (const auto& [freqPair, indices] : clusters) {
        if (!firstCluster) out << ",";
        firstCluster = false;
        const long long minMhz = freqPair.first > 0 ? (freqPair.first + 500) / 1000 : 0;
        const long long maxMhz = freqPair.second > 0 ? (freqPair.second + 500) / 1000 : 0;
        out << "{\"coreIndices\":[";
        for (size_t j = 0; j < indices.size(); ++j) {
            if (j > 0) out << ",";
            out << indices[j];
        }
        out << "],\"minMhz\":" << minMhz << ",\"maxMhz\":" << maxMhz << "}";
    }
    out << "]}";
    return out.str();
}

std::string buildEglJson() {
    std::string eglVendor;
    std::string eglVersion;
    std::string glVendor;
    std::string glRenderer;
    std::string glVersion;
    std::string error;

    // Save any EGL state already bound on this thread so we restore it cleanly.
    const EGLDisplay prevDisplay = eglGetCurrentDisplay();
    const EGLSurface prevDraw = eglGetCurrentSurface(EGL_DRAW);
    const EGLSurface prevRead = eglGetCurrentSurface(EGL_READ);
    const EGLContext prevContext = eglGetCurrentContext();

    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    EGLSurface pbuffer = EGL_NO_SURFACE;
    EGLContext context = EGL_NO_CONTEXT;
    bool initialized = false;

    auto cleanup = [&]() {
        if (display != EGL_NO_DISPLAY && initialized) {
            if (prevDisplay != EGL_NO_DISPLAY && prevContext != EGL_NO_CONTEXT) {
                eglMakeCurrent(prevDisplay, prevDraw, prevRead, prevContext);
            } else {
                eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            }
            if (context != EGL_NO_CONTEXT) {
                eglDestroyContext(display, context);
                context = EGL_NO_CONTEXT;
            }
            if (pbuffer != EGL_NO_SURFACE) {
                eglDestroySurface(display, pbuffer);
                pbuffer = EGL_NO_SURFACE;
            }
            eglTerminate(display);
            initialized = false;
        }
    };

    if (display == EGL_NO_DISPLAY) {
        error = "eglGetDisplay returned EGL_NO_DISPLAY";
    } else {
        EGLint major = 0;
        EGLint minor = 0;
        if (!eglInitialize(display, &major, &minor)) {
            error = "eglInitialize failed";
        } else {
            initialized = true;
            eglVendor = safeEglString(display, EGL_VENDOR);
            eglVersion = safeEglString(display, EGL_VERSION);

            const EGLint configAttribs[] = {
                EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL_RED_SIZE, 8,
                EGL_GREEN_SIZE, 8,
                EGL_BLUE_SIZE, 8,
                EGL_NONE
            };
            EGLConfig config = nullptr;
            EGLint numConfigs = 0;
            if (!eglChooseConfig(display, configAttribs, &config, 1, &numConfigs) || numConfigs <= 0) {
                error = "eglChooseConfig found no ES2 pbuffer config";
            } else {
                const EGLint pbufferAttribs[] = {
                    EGL_WIDTH, 1,
                    EGL_HEIGHT, 1,
                    EGL_NONE
                };
                pbuffer = eglCreatePbufferSurface(display, config, pbufferAttribs);
                if (pbuffer == EGL_NO_SURFACE) {
                    error = "eglCreatePbufferSurface failed";
                } else {
                    const EGLint contextAttribs[] = {
                        EGL_CONTEXT_CLIENT_VERSION, 2,
                        EGL_NONE
                    };
                    context = eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttribs);
                    if (context == EGL_NO_CONTEXT) {
                        error = "eglCreateContext failed";
                    } else if (!eglMakeCurrent(display, pbuffer, pbuffer, context)) {
                        error = "eglMakeCurrent failed";
                    } else {
                        glVendor = safeGlString(GL_VENDOR);
                        glRenderer = safeGlString(GL_RENDERER);
                        glVersion = safeGlString(GL_VERSION);
                    }
                }
            }
        }
    }

    cleanup();

    std::ostringstream out;
    out << "{"
        << "\"available\":" << (error.empty() && !glRenderer.empty() ? "true" : "false") << ","
        << "\"eglVendor\":" << jsonQuoted(eglVendor) << ","
        << "\"eglVersion\":" << jsonQuoted(eglVersion) << ","
        << "\"glVendor\":" << jsonQuoted(glVendor) << ","
        << "\"glRenderer\":" << jsonQuoted(glRenderer) << ","
        << "\"glVersion\":" << jsonQuoted(glVersion) << ","
        << "\"error\":" << jsonQuoted(error)
        << "}";
    return out.str();
}

std::string buildVulkanJson() {
    bool available = false;
    uint32_t apiMajor = 0;
    uint32_t apiMinor = 0;
    uint32_t apiPatch = 0;
    uint32_t vendorId = 0;
    uint32_t deviceId = 0;
    std::string deviceName;
    std::string vendorHint = "UNKNOWN";
    std::string error;
    std::vector<std::string> extensions;

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "FedoraFlowProfiler";
    appInfo.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.pEngineName = "FedoraFlow";
    appInfo.engineVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.apiVersion = VK_API_VERSION_1_0;

    VkInstanceCreateInfo createInfo{};
    createInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    createInfo.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    const VkResult createResult = vkCreateInstance(&createInfo, nullptr, &instance);
    if (createResult != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        error = "vkCreateInstance failed with VkResult=" + std::to_string(static_cast<int>(createResult));
    } else {
        uint32_t deviceCount = 0;
        const VkResult enumResult = vkEnumeratePhysicalDevices(instance, &deviceCount, nullptr);
        if (enumResult != VK_SUCCESS || deviceCount == 0) {
            error = "vkEnumeratePhysicalDevices found no physical devices";
        } else {
            std::vector<VkPhysicalDevice> devices(deviceCount);
            if (vkEnumeratePhysicalDevices(instance, &deviceCount, devices.data()) != VK_SUCCESS) {
                error = "vkEnumeratePhysicalDevices failed fetching devices";
            } else {
                // Prefer integrated/discrete hardware GPU over CPU/software devices.
                VkPhysicalDevice selected = devices[0];
                VkPhysicalDeviceProperties selectedProps{};
                vkGetPhysicalDeviceProperties(selected, &selectedProps);
                int bestRank = (selectedProps.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) ? 3
                             : (selectedProps.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) ? 2
                             : (selectedProps.deviceType == VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU) ? 1
                             : 0;

                for (uint32_t i = 1; i < deviceCount; ++i) {
                    VkPhysicalDeviceProperties candidateProps{};
                    vkGetPhysicalDeviceProperties(devices[i], &candidateProps);
                    const int rank = (candidateProps.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) ? 3
                                   : (candidateProps.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) ? 2
                                   : (candidateProps.deviceType == VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU) ? 1
                                   : 0;
                    if (rank > bestRank) {
                        bestRank = rank;
                        selected = devices[i];
                        selectedProps = candidateProps;
                    }
                }

                available = true;
                apiMajor = VK_API_VERSION_MAJOR(selectedProps.apiVersion);
                apiMinor = VK_API_VERSION_MINOR(selectedProps.apiVersion);
                apiPatch = VK_API_VERSION_PATCH(selectedProps.apiVersion);
                vendorId = selectedProps.vendorID;
                deviceId = selectedProps.deviceID;
                deviceName = selectedProps.deviceName;
                vendorHint = vendorIdToHint(vendorId);

                uint32_t extCount = 0;
                if (vkEnumerateDeviceExtensionProperties(selected, nullptr, &extCount, nullptr) == VK_SUCCESS && extCount > 0) {
                    std::vector<VkExtensionProperties> extProps(extCount);
                    if (vkEnumerateDeviceExtensionProperties(selected, nullptr, &extCount, extProps.data()) == VK_SUCCESS) {
                        const uint32_t limit = std::min(extCount, kMaxVulkanExtensions);
                        extensions.reserve(limit);
                        for (uint32_t i = 0; i < limit; ++i) {
                            extensions.emplace_back(extProps[i].extensionName);
                        }
                    }
                }
            }
        }
        vkDestroyInstance(instance, nullptr);
    }

    std::ostringstream apiStr;
    if (available) {
        apiStr << apiMajor << "." << apiMinor << "." << apiPatch;
    }

    std::ostringstream out;
    out << "{"
        << "\"available\":" << (available ? "true" : "false") << ","
        << "\"apiVersion\":" << jsonQuoted(apiStr.str()) << ","
        << "\"major\":" << apiMajor << ","
        << "\"minor\":" << apiMinor << ","
        << "\"patch\":" << apiPatch << ","
        << "\"vendorId\":" << vendorId << ","
        << "\"deviceId\":" << deviceId << ","
        << "\"vendorHint\":" << jsonQuoted(vendorHint) << ","
        << "\"deviceName\":" << jsonQuoted(deviceName) << ","
        << "\"extensions\":[";
    for (size_t i = 0; i < extensions.size(); ++i) {
        if (i > 0) out << ",";
        out << jsonQuoted(extensions[i]);
    }
    out << "],\"error\":" << jsonQuoted(error) << "}";
    return out.str();
}

long long parseMeminfoLineKb(const std::string& line) {
    const auto colon = line.find(':');
    if (colon == std::string::npos) {
        return -1;
    }
    const char* p = line.c_str() + colon + 1;
    while (*p != '\0' && std::isspace(static_cast<unsigned char>(*p))) {
        ++p;
    }
    char* end = nullptr;
    errno = 0;
    const long long val = std::strtoll(p, &end, 10);
    if (errno != 0 || end == p || val < 0) {
        return -1;
    }
    return val;
}

std::string buildMemoryAndStorageJson(const char* internalFilesDir) {
    long long memTotalKb = 0;
    long long memAvailableKb = -1;
    long long memFreeKb = 0;
    long long buffersKb = 0;
    long long cachedKb = 0;

    std::ifstream meminfo("/proc/meminfo");
    if (meminfo.is_open()) {
        std::string line;
        while (std::getline(meminfo, line)) {
            if (line.rfind("MemTotal:", 0) == 0) {
                const long long v = parseMeminfoLineKb(line);
                if (v >= 0) memTotalKb = v;
            } else if (line.rfind("MemAvailable:", 0) == 0) {
                const long long v = parseMeminfoLineKb(line);
                if (v >= 0) memAvailableKb = v;
            } else if (line.rfind("MemFree:", 0) == 0) {
                const long long v = parseMeminfoLineKb(line);
                if (v >= 0) memFreeKb = v;
            } else if (line.rfind("Buffers:", 0) == 0) {
                const long long v = parseMeminfoLineKb(line);
                if (v >= 0) buffersKb = v;
            } else if (line.rfind("Cached:", 0) == 0) {
                const long long v = parseMeminfoLineKb(line);
                if (v >= 0) cachedKb = v;
            }
        }
    }

    if (memAvailableKb < 0) {
        memAvailableKb = memFreeKb + buffersKb + cachedKb;
    }

    const unsigned long long totalRamBytes = static_cast<unsigned long long>(memTotalKb) * 1024ULL;
    const unsigned long long availableRamBytes = static_cast<unsigned long long>(memAvailableKb) * 1024ULL;

    unsigned long long totalStorageBytes = 0;
    unsigned long long availableStorageBytes = 0;
    std::string storageError;

    if (internalFilesDir != nullptr && internalFilesDir[0] != '\0') {
        struct statvfs vfs{};
        if (statvfs(internalFilesDir, &vfs) == 0) {
            const unsigned long long blockSize = vfs.f_frsize > 0
                ? static_cast<unsigned long long>(vfs.f_frsize)
                : static_cast<unsigned long long>(vfs.f_bsize);
            totalStorageBytes = static_cast<unsigned long long>(vfs.f_blocks) * blockSize;
            availableStorageBytes = static_cast<unsigned long long>(vfs.f_bavail) * blockSize;
        } else {
            storageError = std::string("statvfs failed: ") + std::strerror(errno);
        }
    } else {
        storageError = "internalFilesDir is empty";
    }

    std::ostringstream out;
    out << "{"
        << "\"totalRamBytes\":" << totalRamBytes << ","
        << "\"availableRamBytes\":" << availableRamBytes << ","
        << "\"totalStorageBytes\":" << totalStorageBytes << ","
        << "\"availableStorageBytes\":" << availableStorageBytes << ","
        << "\"storageError\":" << jsonQuoted(storageError)
        << "}";
    return out.str();
}

std::string buildAvfAndKvmJson() {
    struct stat apexStat{};
    errno = 0;
    const int apexRc = stat("/apex/com.android.virt", &apexStat);
    const int apexErr = errno;
    const bool apexPresent = (apexRc == 0 && S_ISDIR(apexStat.st_mode)) ||
                             (apexRc != 0 && (apexErr == EACCES || apexErr == EPERM));

    struct stat kvmStat{};
    errno = 0;
    const int kvmStatRc = stat("/dev/kvm", &kvmStat);
    const int kvmStatErr = errno;
    bool kvmExists = (kvmStatRc == 0);
    bool kvmReadable = false;
    int kvmErrno = 0;
    std::string kvmStatus;

    if (kvmStatRc != 0) {
        if (kvmStatErr == EACCES || kvmStatErr == EPERM) {
            // SELinux denied stat(), indicating the policy controls access to the node.
            kvmExists = true;
            kvmErrno = kvmStatErr;
            kvmStatus = "selinux_denied";
        } else if (kvmStatErr == ENOENT) {
            kvmExists = false;
            kvmErrno = kvmStatErr;
            kvmStatus = "not_present";
        } else {
            kvmErrno = kvmStatErr;
            kvmStatus = "stat_error";
        }
    } else {
        errno = 0;
        const int fd = open("/dev/kvm", O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            close(fd);
            kvmReadable = true;
            kvmStatus = "readable";
        } else {
            kvmErrno = errno;
            if (kvmErrno == EACCES || kvmErrno == EPERM) {
                kvmStatus = "selinux_denied";
            } else {
                kvmStatus = "open_error";
            }
        }
    }

    std::ostringstream out;
    out << "{"
        << "\"apexPresent\":" << (apexPresent ? "true" : "false") << ","
        << "\"kvmExists\":" << (kvmExists ? "true" : "false") << ","
        << "\"kvmReadable\":" << (kvmReadable ? "true" : "false") << ","
        << "\"kvmErrno\":" << kvmErrno << ","
        << "\"kvmStatus\":" << jsonQuoted(kvmStatus)
        << "}";
    return out.str();
}

std::string buildAAudioJson() {
    bool supported = false;
    int32_t resultCode = -1;
    std::string error;

    AAudioStreamBuilder* builder = nullptr;
    const aaudio_result_t res = AAudio_createStreamBuilder(&builder);
    resultCode = static_cast<int32_t>(res);
    if (res == AAUDIO_OK && builder != nullptr) {
        AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_delete(builder);
        supported = true;
    } else {
        const char* text = AAudio_convertResultToText(res);
        error = text != nullptr ? std::string(text) : "AAudio_createStreamBuilder failed";
    }

    std::ostringstream out;
    out << "{"
        << "\"supported\":" << (supported ? "true" : "false") << ","
        << "\"resultCode\":" << resultCode << ","
        << "\"error\":" << jsonQuoted(error)
        << "}";
    return out.str();
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_org_fedoraflow_core_profiler_NativeHardwareBridge_nativeReadCpuTopologyJson(
    JNIEnv* env,
    [[maybe_unused]] jobject thiz
) {
    try {
        return toJString(env, buildCpuTopologyJson());
    } catch (...) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "nativeReadCpuTopologyJson failed");
        return toJString(env, "{}");
    }
}

JNIEXPORT jstring JNICALL
Java_org_fedoraflow_core_profiler_NativeHardwareBridge_nativeQueryEglJson(
    JNIEnv* env,
    [[maybe_unused]] jobject thiz
) {
    try {
        return toJString(env, buildEglJson());
    } catch (...) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "nativeQueryEglJson failed");
        return toJString(env, "{\"available\":false,\"error\":\"native exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_org_fedoraflow_core_profiler_NativeHardwareBridge_nativeQueryVulkanJson(
    JNIEnv* env,
    [[maybe_unused]] jobject thiz
) {
    try {
        return toJString(env, buildVulkanJson());
    } catch (...) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "nativeQueryVulkanJson failed");
        return toJString(env, "{\"available\":false,\"error\":\"native exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_org_fedoraflow_core_profiler_NativeHardwareBridge_nativeQueryMemoryAndStorageJson(
    JNIEnv* env,
    [[maybe_unused]] jobject thiz,
    jstring internalFilesDir
) {
    try {
        JniStringGuard dirGuard(env, internalFilesDir);
        return toJString(env, buildMemoryAndStorageJson(dirGuard.c_str()));
    } catch (...) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "nativeQueryMemoryAndStorageJson failed");
        return toJString(env, "{}");
    }
}

JNIEXPORT jstring JNICALL
Java_org_fedoraflow_core_profiler_NativeHardwareBridge_nativeQueryAvfAndKvmJson(
    JNIEnv* env,
    [[maybe_unused]] jobject thiz
) {
    try {
        return toJString(env, buildAvfAndKvmJson());
    } catch (...) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "nativeQueryAvfAndKvmJson failed");
        return toJString(env, "{}");
    }
}

JNIEXPORT jstring JNICALL
Java_org_fedoraflow_core_profiler_NativeHardwareBridge_nativeQueryAAudioJson(
    JNIEnv* env,
    [[maybe_unused]] jobject thiz
) {
    try {
        return toJString(env, buildAAudioJson());
    } catch (...) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "nativeQueryAAudioJson failed");
        return toJString(env, "{\"supported\":false,\"error\":\"native exception\"}");
    }
}

} // extern "C"
