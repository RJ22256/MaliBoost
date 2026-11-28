// MaliBoost ⇄ lsfg-vk-android bridge.
//
// Frames are shared between MaliBoost's GLES pipeline and LSFG's Vulkan
// device through AHardwareBuffers:
//
//   GL (worker thread) ──blit──► input AHB[n % 2] ──► LSFG (Vulkan) ──► output AHBs
//                                                                        │
//   GL presenter ◄──────────── copied into per-frame GL textures ◄───────┘
//
// Lossless.dll is never bundled. The user picks their own copy; we pull the
// DXBC compute shaders out of its resources, translate them to SPIR-V with
// DXVK's DXBC compiler, store the SPIR-V in app-private storage, and the DLL
// copy is deleted straight after.

#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

#include <volk.h>
#include <pe-parse/parse.h>

#include "extract/trans.hpp"
#include "lsfg_3_1.hpp"
#include "lsfg_3_1p.hpp"

#include <cstdio>
#include <exception>
#include <fstream>
#include <set>
#include <string>
#include <unordered_map>
#include <vector>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MaliBoostLSFG", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MaliBoostLSFG", __VA_ARGS__)

namespace {

// Shader name → Lossless.dll resource id (table from lsfg-vk, MIT).
const std::unordered_map<std::string, uint32_t> kNameIdx = {
    {"mipmaps", 255}, {"alpha[0]", 267}, {"alpha[1]", 268}, {"alpha[2]", 269}, {"alpha[3]", 270},
    {"beta[0]", 275}, {"beta[1]", 276}, {"beta[2]", 277}, {"beta[3]", 278}, {"beta[4]", 279},
    {"gamma[0]", 257}, {"gamma[1]", 259}, {"gamma[2]", 260}, {"gamma[3]", 261}, {"gamma[4]", 262},
    {"delta[0]", 257}, {"delta[1]", 263}, {"delta[2]", 264}, {"delta[3]", 265}, {"delta[4]", 266},
    {"delta[5]", 258}, {"delta[6]", 271}, {"delta[7]", 272}, {"delta[8]", 273}, {"delta[9]", 274},
    {"generate", 256},
    {"p_mipmaps", 255}, {"p_alpha[0]", 290}, {"p_alpha[1]", 291}, {"p_alpha[2]", 292}, {"p_alpha[3]", 293},
    {"p_beta[0]", 298}, {"p_beta[1]", 299}, {"p_beta[2]", 300}, {"p_beta[3]", 301}, {"p_beta[4]", 302},
    {"p_gamma[0]", 280}, {"p_gamma[1]", 282}, {"p_gamma[2]", 283}, {"p_gamma[3]", 284}, {"p_gamma[4]", 285},
    {"p_delta[0]", 280}, {"p_delta[1]", 286}, {"p_delta[2]", 287}, {"p_delta[3]", 288}, {"p_delta[4]", 289},
    {"p_delta[5]", 281}, {"p_delta[6]", 294}, {"p_delta[7]", 295}, {"p_delta[8]", 296}, {"p_delta[9]", 297},
    {"p_generate", 256},
};

std::string gShaderDir;
bool gPerformance = false;
bool gInitialized = false;
int32_t gCtx = -1;

struct SharedImage {
    AHardwareBuffer* ahb = nullptr;
    EGLImageKHR image = EGL_NO_IMAGE_KHR;
    GLuint tex = 0;
};
std::vector<SharedImage> gImages;   // [in0, in1, out0..outN-1]

std::string readFile(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return {};
    return std::string((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
}

std::vector<uint8_t> loadShader(const std::string& name) {
    auto it = kNameIdx.find(name);
    if (it == kNameIdx.end()) throw std::runtime_error("Unknown shader " + name);
    auto data = readFile(gShaderDir + "/" + std::to_string(it->second) + ".spv");
    if (data.empty()) throw std::runtime_error("Missing shader " + name + ": re-import Lossless.dll");
    return {data.begin(), data.end()};
}

void throwJava(JNIEnv* env, const std::string& msg) {
    LOGE("%s", msg.c_str());
    jclass cls = env->FindClass("java/lang/RuntimeException");
    env->ThrowNew(cls, msg.c_str());
}

int onResource(void* user, const peparse::resource& res) {
    auto* out = static_cast<std::unordered_map<uint32_t, std::vector<uint8_t>>*>(user);
    if (res.type != peparse::RT_RCDATA || res.buf == nullptr || res.buf->bufLen == 0) return 0;
    (*out)[res.name] = std::vector<uint8_t>(res.buf->buf, res.buf->buf + res.buf->bufLen);
    return 0;
}

void destroyImages() {
    auto destroyImage = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(eglGetProcAddress("eglDestroyImageKHR"));
    EGLDisplay dpy = eglGetCurrentDisplay();
    for (auto& s : gImages) {
        if (s.tex) glDeleteTextures(1, &s.tex);
        if (s.image != EGL_NO_IMAGE_KHR && destroyImage) destroyImage(dpy, s.image);
        if (s.ahb) AHardwareBuffer_release(s.ahb);
    }
    gImages.clear();
}

} // namespace

extern "C" {

// Returns "" on success or an error message.
JNIEXPORT jstring JNICALL
Java_com_maliboost_app_lsfg_LsfgNative_importDll(JNIEnv* env, jobject, jstring jDll, jstring jOut) {
    const char* dll = env->GetStringUTFChars(jDll, nullptr);
    const char* out = env->GetStringUTFChars(jOut, nullptr);
    std::string err;
    try {
        peparse::parsed_pe* pe = peparse::ParsePEFromFile(dll);
        if (!pe) throw std::runtime_error("That file isn't a valid Lossless.dll");
        std::unordered_map<uint32_t, std::vector<uint8_t>> res;
        peparse::IterRsrc(pe, onResource, &res);
        peparse::DestructParsedPE(pe);

        std::set<uint32_t> ids;
        for (auto& [name, id] : kNameIdx) ids.insert(id);
        for (uint32_t id : ids) {
            auto it = res.find(id);
            if (it == res.end())
                throw std::runtime_error("Shader " + std::to_string(id) +
                    " not found. Is this Lossless Scaling 3.x?");
            auto spirv = Extract::translateShader(it->second);
            std::ofstream f(std::string(out) + "/" + std::to_string(id) + ".spv", std::ios::binary);
            f.write(reinterpret_cast<const char*>(spirv.data()), static_cast<std::streamsize>(spirv.size()));
            if (!f) throw std::runtime_error("Couldn't write shader files");
        }
        LOGI("Imported %zu shaders", ids.size());
    } catch (const std::exception& e) {
        err = e.what();
    }
    env->ReleaseStringUTFChars(jDll, dll);
    env->ReleaseStringUTFChars(jOut, out);
    return env->NewStringUTF(err.c_str());
}

// "name|robustness2(0/1)|ahb(0/1)" for the first Vulkan device, or "" if no Vulkan.
JNIEXPORT jstring JNICALL
Java_com_maliboost_app_lsfg_LsfgNative_probe(JNIEnv* env, jobject) {
    if (volkInitialize() != VK_SUCCESS) return env->NewStringUTF("");
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo ci{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ci.pApplicationInfo = &app;
    VkInstance inst{};
    if (vkCreateInstance(&ci, nullptr, &inst) != VK_SUCCESS) return env->NewStringUTF("");
    volkLoadInstanceOnly(inst);
    uint32_t n = 1;
    VkPhysicalDevice pd{};
    vkEnumeratePhysicalDevices(inst, &n, &pd);
    std::string result;
    if (n > 0 && pd) {
        VkPhysicalDeviceProperties p;
        vkGetPhysicalDeviceProperties(pd, &p);
        uint32_t ec = 0;
        vkEnumerateDeviceExtensionProperties(pd, nullptr, &ec, nullptr);
        std::vector<VkExtensionProperties> exts(ec);
        vkEnumerateDeviceExtensionProperties(pd, nullptr, &ec, exts.data());
        bool rob = false, ahb = false;
        for (auto& e : exts) {
            std::string s = e.extensionName;
            rob |= s == "VK_EXT_robustness2";
            ahb |= s == "VK_ANDROID_external_memory_android_hardware_buffer";
        }
        result = std::string(p.deviceName) + "|" + (rob ? "1" : "0") + "|" + (ahb ? "1" : "0");
    }
    vkDestroyInstance(inst, nullptr);
    return env->NewStringUTF(result.c_str());
}

JNIEXPORT void JNICALL
Java_com_maliboost_app_lsfg_LsfgNative_init(JNIEnv* env, jobject, jstring jDir,
        jfloat flowScale, jint generationCount, jboolean performance) {
    if (gInitialized) return;
    const char* dir = env->GetStringUTFChars(jDir, nullptr);
    gShaderDir = dir;
    env->ReleaseStringUTFChars(jDir, dir);
    gPerformance = performance;
    try {
        // 0x1463ABAC = "use the first physical device" in lsfg-vk.
        const uint64_t anyDevice = 0x1463ABAC;
        const float internalScale = 1.0f / flowScale;
        if (gPerformance)
            LSFG_3_1P::initialize(anyDevice, false, internalScale, static_cast<uint64_t>(generationCount), loadShader);
        else
            LSFG_3_1::initialize(anyDevice, false, internalScale, static_cast<uint64_t>(generationCount), loadShader);
        gInitialized = true;
    } catch (const std::exception& e) {
        throwJava(env, std::string("LSFG init failed: ") + e.what());
    }
}

// Must be called on a thread with a current GL context. Returns GL texture
// names [in0, in1, out0, …] backed by the shared AHardwareBuffers.
JNIEXPORT jintArray JNICALL
Java_com_maliboost_app_lsfg_LsfgNative_createContext(JNIEnv* env, jobject, jint w, jint h, jint outputs) {
    auto getClientBuffer = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(
        eglGetProcAddress("eglGetNativeClientBufferANDROID"));
    auto createImage = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(eglGetProcAddress("eglCreateImageKHR"));
    auto targetTexture = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
        eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    if (!getClientBuffer || !createImage || !targetTexture) {
        throwJava(env, "GPU driver lacks EGL AHardwareBuffer support");
        return nullptr;
    }
    EGLDisplay dpy = eglGetCurrentDisplay();
    destroyImages();
    try {
        for (int i = 0; i < 2 + outputs; i++) {
            AHardwareBuffer_Desc d{};
            d.width = static_cast<uint32_t>(w);
            d.height = static_cast<uint32_t>(h);
            d.layers = 1;
            d.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
            d.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER;
            SharedImage s;
            if (AHardwareBuffer_allocate(&d, &s.ahb) != 0)
                throw std::runtime_error("AHardwareBuffer_allocate failed");
            const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
            s.image = createImage(dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID,
                                  getClientBuffer(s.ahb), attrs);
            if (s.image == EGL_NO_IMAGE_KHR) throw std::runtime_error("eglCreateImageKHR failed");
            glGenTextures(1, &s.tex);
            glBindTexture(GL_TEXTURE_2D, s.tex);
            targetTexture(GL_TEXTURE_2D, s.image);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            gImages.push_back(s);
        }
        std::vector<AHardwareBuffer*> outs;
        for (int i = 0; i < outputs; i++) outs.push_back(gImages[2 + i].ahb);
        const VkExtent2D extent{static_cast<uint32_t>(w), static_cast<uint32_t>(h)};
        gCtx = gPerformance
            ? LSFG_3_1P::createContextFromAHB(gImages[0].ahb, gImages[1].ahb, outs, extent, VK_FORMAT_R8G8B8A8_UNORM)
            : LSFG_3_1::createContextFromAHB(gImages[0].ahb, gImages[1].ahb, outs, extent, VK_FORMAT_R8G8B8A8_UNORM);
    } catch (const std::exception& e) {
        destroyImages();
        throwJava(env, std::string("LSFG context failed: ") + e.what());
        return nullptr;
    }
    jintArray arr = env->NewIntArray(static_cast<jsize>(gImages.size()));
    std::vector<jint> ids;
    for (auto& s : gImages) ids.push_back(static_cast<jint>(s.tex));
    env->SetIntArrayRegion(arr, 0, static_cast<jsize>(ids.size()), ids.data());
    return arr;
}

// Generate frames between the previous input and the one just written.
// Blocks until LSFG's device is idle, so outputs are safe to read from GL.
JNIEXPORT void JNICALL
Java_com_maliboost_app_lsfg_LsfgNative_present(JNIEnv* env, jobject) {
    if (gCtx < 0) return;
    try {
        if (gPerformance) { LSFG_3_1P::presentContext(gCtx, -1, {}); LSFG_3_1P::waitIdle(); }
        else { LSFG_3_1::presentContext(gCtx, -1, {}); LSFG_3_1::waitIdle(); }
    } catch (const std::exception& e) {
        throwJava(env, std::string("LSFG present failed: ") + e.what());
    }
}

JNIEXPORT void JNICALL
Java_com_maliboost_app_lsfg_LsfgNative_destroy(JNIEnv*, jobject) {
    try {
        if (gCtx >= 0) {
            if (gPerformance) LSFG_3_1P::deleteContext(gCtx); else LSFG_3_1::deleteContext(gCtx);
        }
        if (gInitialized) {
            if (gPerformance) LSFG_3_1P::finalize(); else LSFG_3_1::finalize();
        }
    } catch (const std::exception& e) {
        LOGE("destroy: %s", e.what());
    }
    gCtx = -1;
    gInitialized = false;
    destroyImages();
}

} // extern "C"
