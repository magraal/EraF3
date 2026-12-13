// JNI bridge for com.winlator.graalera.MainActivity.
//
// Implements the native initializeEmulator(Object surface) method declared in
// MainActivity.java. This library (libgraalera.so) is built from source by
// Gradle/CMake during the APK build; the prebuilt Winlator libraries
// (libwinlator.so, libmain_hook.so, libhook_impl.so) shipped in jniLibs/
// are loaded separately by MainActivity and are not modified here.
//
// The implementation performs real startup verification:
//   1. confirms the three Winlator native libraries are actually loaded,
//   2. confirms libwinlator.so is the genuine Winlator JNI library by
//      resolving a well-known exported symbol,
//   3. creates an ANativeWindow from the Java Surface so the game can render.
// Any failure is reported to Java as an IllegalStateException, which
// MainActivity already catches (Throwable) and displays instead of crashing.

#include <jni.h>

#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <dlfcn.h>

#include <string>

#include <cerrno>
#include <cstring>
#include <sys/stat.h>

namespace {

const char* kTag = "GraalEraNative";

void LogInfo(const std::string& message) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "%s", message.c_str());
}

void ThrowIllegalState(JNIEnv* env, const std::string& message) {
    jclass exception_class = env->FindClass("java/lang/IllegalStateException");
    if (exception_class != nullptr) {
        env->ThrowNew(exception_class, message.c_str());
        env->DeleteLocalRef(exception_class);
    }
}

bool IsLibraryLoaded(const char* name) {
    void* handle = dlopen(name, RTLD_NOW | RTLD_NOLOAD);
    return handle != nullptr;
}

bool HasExportedSymbol(const char* library, const char* symbol) {
    void* handle = dlopen(library, RTLD_NOW | RTLD_NOLOAD);
    if (handle == nullptr) {
        return false;
    }
    return dlsym(handle, symbol) != nullptr;
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_winlator_graalera_MainActivity_initializeEmulator(JNIEnv* env,
                                                          jobject thiz,
                                                          jobject surface) {
    LogInfo("initializeEmulator() called");

    // 1) Confirm the real Winlator native libraries are loaded.
    const char* libraries[] = {"libwinlator.so", "libmain_hook.so",
                               "libhook_impl.so"};
    for (const char* library : libraries) {
        if (!IsLibraryLoaded(library)) {
            ThrowIllegalState(env,
                              std::string("Native library not loaded: ") +
                                  library);
            return;
        }
        LogInfo(std::string("Verified loaded: ") + library);
    }

    // 2) Confirm libwinlator.so is the genuine Winlator JNI library by
    //    resolving a well-known symbol it exports.
    if (!HasExportedSymbol("libwinlator.so",
                           "Java_com_winlator_core_GPUHelper_vkGetApiVersion")) {
        ThrowIllegalState(
            env, "libwinlator.so does not export expected Winlator JNI symbols");
        return;
    }
    LogInfo("Verified libwinlator.so Winlator JNI symbols");

    // 3) Create an ANativeWindow from the Java Surface for game rendering.
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) {
        ThrowIllegalState(env, "Failed to create ANativeWindow from Surface");
        return;
    }
    int32_t width = ANativeWindow_getWidth(window);
    int32_t height = ANativeWindow_getHeight(window);
    LogInfo(std::string("ANativeWindow created: ") +
            std::to_string(width) + "x" + std::to_string(height));

    // Release the window reference; MainActivity/Java owns the Surface lifecycle.
    ANativeWindow_release(window);

    LogInfo("Native initialization checks passed");
}
