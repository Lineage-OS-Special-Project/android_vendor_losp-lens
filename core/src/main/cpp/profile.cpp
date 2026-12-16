// GPCam photo finishing on Android bitmaps: colour profiles.
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <vector>

#include "pool.h"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "GPCam", __VA_ARGS__)

using gpcam::pfor;

extern "C" JNIEXPORT void JNICALL Java_app_gpcam_NativePipeline_applyProfile(JNIEnv* env, jobject, jobject bmp,
                                                                             jint profile) {
    AndroidBitmapInfo info;
    void* px = nullptr;
    if (AndroidBitmap_getInfo(env, bmp, &info) != 0 || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;
    if (AndroidBitmap_lockPixels(env, bmp, &px) != 0) return;
    float sat = 1.f, vib = 0.f, s = 0.f;
    if (profile == 1) vib = 0.18f;
    if (profile == 2) {
        sat = 1.15f;
        s = 0.35f;
    }
    if (profile == 3) {
        sat = 0.f;
        s = 0.25f;
    }
    uint8_t lut[256];
    for (int i = 0; i < 256; i++) {
        float x = i / 255.f, sm = x * x * (3 - 2 * x);
        lut[i] = (uint8_t)std::clamp((int)std::lround((x + (sm - x) * s) * 255.f), 0, 255);
    }
    int satQ8 = (int)std::lround(sat * 256), vibQ8 = (int)std::lround(vib * 256);
    bool mono = profile == 3;
    pfor((int)info.height, [&](int y) {
        uint8_t* row = static_cast<uint8_t*>(px) + (size_t)y * info.stride;
        for (uint32_t x = 0; x < info.width; x++) {
            uint8_t* p = row + x * 4;
            int r = p[0], g = p[1], b = p[2];
            int luma = (77 * r + 150 * g + 29 * b) >> 8;
            if (mono) {
                p[0] = p[1] = p[2] = lut[luma];
                continue;
            }
            int sq = satQ8;
            if (vibQ8) sq = (sq * (256 + vibQ8 * (255 - (std::max({r, g, b}) - std::min({r, g, b}))) / 255)) >> 8;
            p[0] = lut[std::clamp(luma + (((r - luma) * sq) >> 8), 0, 255)];
            p[1] = lut[std::clamp(luma + (((g - luma) * sq) >> 8), 0, 255)];
            p[2] = lut[std::clamp(luma + (((b - luma) * sq) >> 8), 0, 255)];
        }
    });
    AndroidBitmap_unlockPixels(env, bmp);
}
