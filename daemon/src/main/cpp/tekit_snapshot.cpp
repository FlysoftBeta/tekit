#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <jni.h>
#include <cstdint>
#include <vector>

#define LOG_TAG "tekit-daemon-snapshot"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

jintArray copyStridedRgba(JNIEnv* env, const uint8_t* pixels, uint32_t width, uint32_t height,
        uint32_t stridePixels, bool sourceIsRgba) {
    const jint count = static_cast<jint>(width * height);
    jintArray result = env->NewIntArray(count);
    if (result == nullptr) {
        return nullptr;
    }
    jint* out = env->GetIntArrayElements(result, nullptr);
    if (out == nullptr) {
        return nullptr;
    }
    for (uint32_t y = 0; y < height; y++) {
        const auto* row = reinterpret_cast<const uint32_t*>(
                pixels + static_cast<size_t>(y) * stridePixels * 4);
        for (uint32_t x = 0; x < width; x++) {
            const uint32_t source = row[x];
            const uint32_t alpha = sourceIsRgba ? (source & 0xFF000000u) : 0xFF000000u;
            out[y * width + x] = static_cast<jint>(
                    alpha |
                    ((source & 0x000000FFu) << 16) |
                    ((source & 0x0000FF00u)) |
                    ((source & 0x00FF0000u) >> 16));
        }
    }
    env->ReleaseIntArrayElements(result, out, 0);
    return result;
}

/**
 * Task snapshots are usually GPU-only gralloc buffers, so AHardwareBuffer_lock can fail. The EGL
 * path imports the buffer as an EGLImage and reads it back through a framebuffer; it needs no
 * Android UI, only a pbuffer context.
 */
jintArray readWithEgl(JNIEnv* env, AHardwareBuffer* buffer, const AHardwareBuffer_Desc& desc) {
    auto createImage = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(
            eglGetProcAddress("eglCreateImageKHR"));
    auto destroyImage = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(
            eglGetProcAddress("eglDestroyImageKHR"));
    auto targetTexture = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
            eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    if (createImage == nullptr || destroyImage == nullptr || targetTexture == nullptr) {
        LOGE("EGL image extensions are unavailable");
        return nullptr;
    }

    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display == EGL_NO_DISPLAY || eglInitialize(display, nullptr, nullptr) == EGL_FALSE) {
        LOGE("cannot initialize EGL");
        return nullptr;
    }

    const EGLint configAttributes[] = {
            EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_RED_SIZE, 8,
            EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8,
            EGL_ALPHA_SIZE, 8,
            EGL_NONE,
    };
    EGLConfig config = nullptr;
    EGLint configCount = 0;
    if (eglChooseConfig(display, configAttributes, &config, 1, &configCount) == EGL_FALSE ||
            configCount == 0) {
        eglTerminate(display);
        return nullptr;
    }

    const EGLint contextAttributes[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttributes);
    const EGLint surfaceAttributes[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, surfaceAttributes);
    if (context == EGL_NO_CONTEXT || surface == EGL_NO_SURFACE ||
            eglMakeCurrent(display, surface, surface, context) == EGL_FALSE) {
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface);
        eglTerminate(display);
        return nullptr;
    }

    const EGLint imageAttributes[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    EGLImageKHR image = createImage(
            display,
            EGL_NO_CONTEXT,
            EGL_NATIVE_BUFFER_ANDROID,
            reinterpret_cast<EGLClientBuffer>(buffer),
            imageAttributes);
    if (image == EGL_NO_IMAGE_KHR) {
        LOGE("cannot create an EGL image for the snapshot");
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(display, surface);
        eglDestroyContext(display, context);
        eglTerminate(display);
        return nullptr;
    }

    GLuint texture = 0;
    GLuint framebuffer = 0;
    glGenTextures(1, &texture);
    glBindTexture(GL_TEXTURE_2D, texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    targetTexture(GL_TEXTURE_2D, image);
    glGenFramebuffers(1, &framebuffer);
    glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
        LOGE("snapshot framebuffer is incomplete");
        glDeleteFramebuffers(1, &framebuffer);
        glDeleteTextures(1, &texture);
        destroyImage(display, image);
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(display, surface);
        eglDestroyContext(display, context);
        eglTerminate(display);
        return nullptr;
    }

    std::vector<uint8_t> rgba(static_cast<size_t>(desc.width) * desc.height * 4);
    glViewport(0, 0, static_cast<GLsizei>(desc.width), static_cast<GLsizei>(desc.height));
    glPixelStorei(GL_PACK_ALIGNMENT, 1);
    glReadPixels(0, 0, static_cast<GLsizei>(desc.width), static_cast<GLsizei>(desc.height),
            GL_RGBA, GL_UNSIGNED_BYTE, rgba.data());
    glFinish();

    jintArray result = nullptr;
    if (glGetError() == GL_NO_ERROR) {
        // glReadPixels returns bottom-up; copy row by row in the correct orientation.
        const jint count = static_cast<jint>(desc.width * desc.height);
        result = env->NewIntArray(count);
        if (result != nullptr) {
            jint* out = env->GetIntArrayElements(result, nullptr);
            if (out != nullptr) {
                for (uint32_t y = 0; y < desc.height; y++) {
                    const uint8_t* row = rgba.data() +
                            static_cast<size_t>(desc.height - 1 - y) * desc.width * 4;
                    for (uint32_t x = 0; x < desc.width; x++) {
                        const uint8_t* pixel = row + x * 4;
                        out[y * desc.width + x] = static_cast<jint>(
                                (static_cast<uint32_t>(pixel[3]) << 24) |
                                (static_cast<uint32_t>(pixel[0]) << 16) |
                                (static_cast<uint32_t>(pixel[1]) << 8) |
                                static_cast<uint32_t>(pixel[2]));
                    }
                }
                env->ReleaseIntArrayElements(result, out, 0);
            } else {
                result = nullptr;
            }
        }
    }

    glDeleteFramebuffers(1, &framebuffer);
    glDeleteTextures(1, &texture);
    destroyImage(display, image);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(display, surface);
    eglDestroyContext(display, context);
    eglTerminate(display);
    return result;
}

}  // namespace

/**
 * Android 9's GraphicBuffer Java object stores its native android::GraphicBuffer pointer in
 * mNativeObject. AHardwareBuffer and GraphicBuffer share the same pointer in this release
 * (AHardwareBuffer_from_GraphicBuffer is a reinterpret_cast), so the C API can describe it.
 */
extern "C" JNIEXPORT jintArray JNICALL
Java_app_tekit_daemon_TaskSnapshots_nativeDecode(
        JNIEnv* env, jobject /*thiz*/, jobject graphic_buffer) {
    if (graphic_buffer == nullptr) {
        return nullptr;
    }
    jclass clazz = env->GetObjectClass(graphic_buffer);
    if (clazz == nullptr) {
        return nullptr;
    }
    jfieldID field = env->GetFieldID(clazz, "mNativeObject", "J");
    if (field == nullptr) {
        env->ExceptionClear();
        LOGE("GraphicBuffer has no mNativeObject field");
        return nullptr;
    }
    jlong native = env->GetLongField(graphic_buffer, field);
    if (native == 0) {
        return nullptr;
    }
    auto* buffer = reinterpret_cast<AHardwareBuffer*>(native);
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(buffer, &desc);
    if (desc.width == 0 || desc.height == 0) {
        LOGE("invalid snapshot buffer %ux%u", desc.width, desc.height);
        return nullptr;
    }

    void* pixels = nullptr;
    const int status = AHardwareBuffer_lock(
            buffer, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, nullptr, &pixels);
    if (status == 0 && pixels != nullptr) {
        const bool rgba = desc.format == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        const bool rgbx = desc.format == AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM;
        if (rgba || rgbx) {
            jintArray result = copyStridedRgba(
                    env,
                    static_cast<const uint8_t*>(pixels),
                    desc.width,
                    desc.height,
                    desc.stride,
                    rgba);
            AHardwareBuffer_unlock(buffer, nullptr);
            if (result != nullptr) {
                return result;
            }
        } else {
            LOGE("unsupported snapshot format %u", desc.format);
            AHardwareBuffer_unlock(buffer, nullptr);
        }
    }

    return readWithEgl(env, buffer, desc);
}
