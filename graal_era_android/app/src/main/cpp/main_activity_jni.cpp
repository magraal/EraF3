// JNI bridge for com.winlator.graalera.MainActivity.
//
// Implements the native initializeEmulator() method declared in
// MainActivity.java. This library (libgraalera.so) is built from source by
// Gradle/CMake during the APK build; the prebuilt Winlator libraries
// (libwinlator.so, libmain_hook.so, libhook_impl.so) shipped in jniLibs/
// are loaded separately by MainActivity and are not modified here.
//
// The implementation performs real startup verification:
//   1. confirms the three Winlator native libraries are actually loaded,
//   2. confirms libwinlator.so is the genuine Winlator JNI library by
//      resolving a well-known exported symbol,
//   3. confirms the bundled game executable (assets/graal/Era.exe) exists
//      and is a valid PE image (MZ header).
// Any failure is reported to Java as an IllegalStateException, which
// MainActivity already catches (Throwable) and displays instead of crashing.

#include <jni.h>

#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <dlfcn.h>

#include <string>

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

// Returns true when assets/graal/Era.exe exists and starts with the PE
// "MZ" header. On failure, `detail` describes the problem.
bool CheckEraExeAsset(JNIEnv* env, jobject thiz, std::string& detail) {
    jclass activity_class = env->FindClass("android/app/Activity");
    if (activity_class == nullptr) {
        env->ExceptionClear();
        detail = "android.app.Activity class not found";
        return false;
    }
    jmethodID get_assets = env->GetMethodID(
        activity_class, "getAssets", "()Landroid/content/res/AssetManager;");
    env->DeleteLocalRef(activity_class);
    if (get_assets == nullptr) {
        env->ExceptionClear();
        detail = "Activity.getAssets() method not found";
        return false;
    }

    jobject asset_manager_obj = env->CallObjectMethod(thiz, get_assets);
    if (asset_manager_obj == nullptr) {
        env->ExceptionClear();
        detail = "getAssets() returned null";
        return false;
    }
    AAssetManager* asset_manager = AAssetManager_fromJava(env, asset_manager_obj);
    env->DeleteLocalRef(asset_manager_obj);
    if (asset_manager == nullptr) {
        detail = "AAssetManager_fromJava failed";
        return false;
    }

    AAsset* asset = AAssetManager_open(asset_manager, "graal/Era.exe",
                                       AASSET_MODE_STREAMING);
    if (asset == nullptr) {
        detail = "assets/graal/Era.exe not found in APK";
        return false;
    }
    char header[2] = {0, 0};
    int32_t read = AAsset_read(asset, header, sizeof(header));
    AAsset_close(asset);
    if (read != 2 || header[0] != 'M' || header[1] != 'Z') {
        detail = "assets/graal/Era.exe is not a valid PE executable";
        return false;
    }
    detail = "Era.exe verified (PE/MZ header)";
    return true;
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_winlator_graalera_MainActivity_initializeEmulator(JNIEnv* env,
                                                          jobject thiz) {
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

    // 3) Confirm the bundled game executable is present and valid.
    std::string detail;
    if (!CheckEraExeAsset(env, thiz, detail)) {
        ThrowIllegalState(env, detail);
        return;
    }
    LogInfo(detail);

    LogInfo("Native initialization checks passed");
}
