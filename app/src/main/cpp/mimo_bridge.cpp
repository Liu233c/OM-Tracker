// Optional arm64 adapter for the exact Mimo build pinned by MimoBundle.
// Only used in the private :mimo process. No DJI code or weights linked at build time.
#include <jni.h>
#include <arm_neon.h>
#include <dlfcn.h>
#include <array>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include "mimo_motion.h"

namespace {
constexpr int width = 360, height = 640, pixels = width * height;
using namespace std::chrono;
int64_t wallUs() { return duration_cast<microseconds>(system_clock::now().time_since_epoch()).count(); }
int64_t steadyUs() { return duration_cast<microseconds>(steady_clock::now().time_since_epoch()).count(); }

// Opaque fields are zero-initialized. This is a private, version-specific ABI.
struct Init {
    const char *model, *cfg, *logs, *thirdParty;
    uint32_t format = 3;
    uint16_t w = width, h = height;
    uint8_t reserved[32]{};
    const char* remote = "";
};
struct Image {
    uint8_t* data;
    uint64_t planes[2]{};
    int format = 20000, w = width, h = height, count = 1, stride = w * 3, unused = 0, lines = h;
    uint8_t reserved[36]{};
    int64_t timestampUs;
    uint32_t frame;
    uint32_t orientation = 0;
    int gap = 0, mirror = 0, flags = 0, front = 0, back = 1;
    uint8_t tail[64]{};
};
struct Request {
    int64_t time = 0;
    uint32_t command = 0x100, action = 1, mode = 1;
    float box[4]{}; // normalized center x/y, width, height
    uint8_t tail[64]{};
};
struct Header {
    int64_t deliveredUs, capturedUs;
    uint32_t frame;
};
struct Simplified {
    int64_t timestampUs;
    uint16_t w, h;
    uint8_t type, mode, state, category;
    int32_t target;
    float box[4];
    uint8_t reserved[32];
};
struct Callback {
    void* context;
    int (*receive)(const Header*, void*, void*);
};
static_assert(offsetof(Init, remote) == 72 && offsetof(Image, timestampUs) == 88);
static_assert(offsetof(Request, box) == 20 && offsetof(Simplified, box) == 20 && sizeof(Simplified) >= 68);

struct Api {
    int (*init)(Init*, const char*, void**);
    int (*start)(Request*, Callback*, void*);
    int (*select)(Image*, Request*, void*);
    int (*push)(Image*, void*, int);
    void (*simplify)(const Header*, Simplified*);
    int (*deinit)(void*);
} api{};
void* handle = nullptr;
bool started = false;
uint32_t sequence = 0;
std::array<uint8_t, pixels * 3> rgb{};
std::string model, config, logs, third;

// All JNI calls are serialized by the service. Callbacks arrive on vendor threads.
// Check both timestamp and sequence so callbacks cannot leak across selections.
struct Stamp { uint32_t frame; int64_t epoch, steady; };
std::mutex lock;
std::array<Stamp, 16> submitted{};
Stamp latest{};
Simplified result{};
uint32_t consumed = 0;
MotionPatch motion;
int64_t anchorUs = 0;

bool valid(const float* b) {
    return b[0] >= 0 && b[0] <= 1 && b[1] >= 0 && b[1] <= 1 &&
           b[2] >= .002f && b[2] <= 1 && b[3] >= .002f && b[3] <= 1;
}

int receive(const Header* header, void*, void*) {
    if (!header) return 0;
    Simplified box{};
    api.simplify(header, &box);
    std::lock_guard<std::mutex> guard(lock);
    const auto& stamp = submitted[header->frame % submitted.size()];
    if (stamp.frame == header->frame && stamp.epoch == header->capturedUs &&
        stamp.frame > latest.frame) {
        latest = stamp;
        result = box;
    }
    return 0;
}
Callback callback{nullptr, receive};

bool load(const std::string& dir) {
    // Keep the dependency chain resident for the lifetime of this process.
    if (api.deinit) return true;
    void* lib = nullptr;
    for (auto name : {"libc++_shared.so", "libdMNN.so", "libopencv_world.so",
                      "libdInfer.so", "libml_vot.so"}) {
        lib = dlopen((dir + name).c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!lib) return false;
    }
    Api a{
        reinterpret_cast<decltype(api.init)>(dlsym(lib, "mlVotInitHandle")),
        reinterpret_cast<decltype(api.start)>(dlsym(lib, "mlVotStartAyncHandle")),
        reinterpret_cast<decltype(api.select)>(dlsym(lib, "mlVotSetSyncHandle")),
        reinterpret_cast<decltype(api.push)>(dlsym(lib, "mlVotPushImage")),
        reinterpret_cast<decltype(api.simplify)>(dlsym(lib, "mlVotSimplify")),
        reinterpret_cast<decltype(api.deinit)>(dlsym(lib, "mlVotDeinitHandle"))
    };
    if (!a.init || !a.start || !a.select || !a.push || !a.simplify || !a.deinit) return false;
    api = a;
    return true;
}

void stop() {
    if (started) {
        Request end{};
        end.command = 0x200;
        end.action = 0;
        api.start(&end, nullptr, handle);
        started = false;
    }
    std::lock_guard<std::mutex> guard(lock);
    submitted.fill({});
    latest = {};
    consumed = 0;
    anchorUs = 0;
    motion = {};
}

bool convert(JNIEnv* env, jobject buffer, Image& image) {
    if (!buffer || env->GetDirectBufferCapacity(buffer) < pixels * 4) return false;
    auto* rgba = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    if (!rgba) return false;
    for (int i = 0; i < pixels; i += 16) {
        const auto v = vld4q_u8(rgba + i * 4);
        const uint8x16x3_t color{{v.val[0], v.val[1], v.val[2]}};
        vst3q_u8(rgb.data() + i * 3, color);
    }
    image.data = rgb.data();
    image.timestampUs = wallUs();
    image.frame = ++sequence;
    std::lock_guard<std::mutex> guard(lock);
    submitted[sequence % submitted.size()] = {sequence, image.timestampUs, steadyUs()};
    return true;
}
} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_liu233_omtracker_MimoNative_open(JNIEnv* env, jobject, jstring path) {
    if (handle) return false;
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (!chars) return false;
    std::string root(chars);
    env->ReleaseStringUTFChars(path, chars);
    root += "/";
    if (!load(root)) return false;
    model = root + "HG302/model/";
    config = root + "HG302/cfg/";
    logs = root + "storage/";
    third = root + "HG302/third_party/";
    Init init{model.c_str(), config.c_str(), logs.c_str(), third.c_str()};
    return api.init(&init, "om_tk", &handle) == 0 && handle;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_liu233_omtracker_MimoNative_seed(JNIEnv* env, jobject, jobject buffer, jfloatArray box) {
    if (!handle || env->GetArrayLength(box) != 4) return false;
    stop();
    Request request{};
    if (api.start(&request, &callback, handle) != 0) return false;
    started = true;
    Image image{};
    request.action = request.mode = 2;
    env->GetFloatArrayRegion(box, 0, 4, request.box);
    float original[4];
    std::copy_n(request.box, 4, original);
    // The native proposal stage can snap to a high-contrast border. Inset the seed by
    // 5% on each side, while keeping the user's full selection for local alignment.
    if (!valid(original)) {
        stop();
        return false;
    }
    for (int i = 0; i < 2; i++) {
        const float limit = 2.f * std::min(original[i], 1.f - original[i]);
        request.box[i + 2] = std::min(limit, original[i + 2] * 0.90f);
    }
    if (valid(request.box) && convert(env, buffer, image) && api.select(&image, &request, handle) == 0) {
        motion.seed(image.frame, image.data, original);
        anchorUs = steadyUs();
        return true;
    }
    stop();
    return false;
}

// 2 = matched on current pixels, 1 = native box, 0 = pending, -1 = lost, -2 = runtime failure.
extern "C" JNIEXPORT jint JNICALL
Java_com_liu233_omtracker_MimoNative_frame(JNIEnv* env, jobject, jobject buffer, jfloatArray out) {
    Image image{};
    if (!started || env->GetArrayLength(out) < 6 || !convert(env, buffer, image) ||
        api.push(&image, nullptr, 0) != 0) return -2;
    Simplified detection{};
    bool fresh;
    {
        std::lock_guard<std::mutex> guard(lock);
        fresh = latest.frame != consumed;
        if (fresh) {
            consumed = latest.frame;
            detection = result;
            anchorUs = latest.steady;
        }
    }
    if (fresh && (detection.state != 1 || detection.w != width || detection.h != height ||
                  !valid(detection.box))) {
        motion.lose();
        anchorUs = 0;
        return -1;
    }
    const float age = (steadyUs() - anchorUs) * .001f;
    if (!anchorUs || age > 250.f) {
        motion.lose();
        return 0;
    }
    float values[6]{};
    const int status = motion.update(image.frame, image.data, consumed,
                                     fresh ? detection.box : nullptr, values);
    // Keep pixel history during startup, but the user's seed alone is not a model
    // lock. Wait for an actual valid callback before publishing optical matches.
    if (!consumed || age > 100.f) return 0;
    if (status > 0) {
        values[4] = age;
        values[5] = status == 2 ? 0.f : float(sequence - consumed);
        env->SetFloatArrayRegion(out, 0, 6, values);
    }
    return status;
}

extern "C" JNIEXPORT void JNICALL
Java_com_liu233_omtracker_MimoNative_stop(JNIEnv*, jobject) { stop(); }

extern "C" JNIEXPORT void JNICALL
Java_com_liu233_omtracker_MimoNative_release(JNIEnv*, jobject) {
    stop();
    if (handle) api.deinit(handle);
    handle = nullptr;
    rgb.fill(0);
}
