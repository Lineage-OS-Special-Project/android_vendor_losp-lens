// GPCam portrait: subject matte (segmentation) + relative depth -> lens blur of the background only.
// Subject pixels are never rewritten: only pixels with a non-zero circle of confusion are written back.
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <vector>

#include "pool.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "GPCam", __VA_ARGS__)

namespace {

using gpcam::pfor;

struct P {
    int w = 0, h = 0;
    std::vector<float> d;
    P() = default;
    P(int w_, int h_, float v = 0.f) : w(w_), h(h_), d((size_t)w_ * h_, v) {}
    float& at(int x, int y) { return d[(size_t)y * w + x]; }
    float at(int x, int y) const { return d[(size_t)y * w + x]; }
    float sample(float fx, float fy) const {
        fx = std::clamp(fx, 0.f, w - 1.f);
        fy = std::clamp(fy, 0.f, h - 1.f);
        int x0 = (int)fx, y0 = (int)fy, x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
        float ax = fx - x0, ay = fy - y0;
        return (at(x0, y0) * (1 - ax) + at(x1, y0) * ax) * (1 - ay) + (at(x0, y1) * (1 - ax) + at(x1, y1) * ax) * ay;
    }
};

float smooth(float x) {
    x = std::clamp(x, 0.f, 1.f);
    return x * x * (3.f - 2.f * x);
}

float srgbDec(float v) { return v <= 0.04045f ? v / 12.92f : std::pow((v + 0.055f) / 1.055f, 2.4f); }
float srgbEnc(float v) {
    v = std::clamp(v, 0.f, 1.f);
    return v <= 0.0031308f ? v * 12.92f : 1.055f * std::pow(v, 1.f / 2.4f) - 0.055f;
}

P boxBlur(const P& s, int r) {
    P t(s.w, s.h), o(s.w, s.h);
    pfor(s.h, [&](int y) {
        double acc = 0;
        for (int x = -r; x <= r; x++) acc += s.at(std::clamp(x, 0, s.w - 1), y);
        for (int x = 0; x < s.w; x++) {
            t.at(x, y) = (float)(acc / (2 * r + 1));
            acc += s.at(std::min(x + r + 1, s.w - 1), y) - s.at(std::max(x - r, 0), y);
        }
    });
    const int strip = 64;
    const float inv = 1.f / (2 * r + 1);
    pfor((s.w + strip - 1) / strip, [&](int sidx) {
        const int x0 = sidx * strip, n = std::min(strip, s.w - x0);
        double acc[64];
        for (int i = 0; i < n; i++) acc[i] = 0;
        for (int y = -r; y <= r; y++) {
            const float* row = &t.d[(size_t)std::clamp(y, 0, s.h - 1) * s.w + x0];
            for (int i = 0; i < n; i++) acc[i] += row[i];
        }
        for (int y = 0; y < s.h; y++) {
            float* out = &o.d[(size_t)y * s.w + x0];
            const float* add = &t.d[(size_t)std::min(y + r + 1, s.h - 1) * s.w + x0];
            const float* sub = &t.d[(size_t)std::max(y - r, 0) * s.w + x0];
            for (int i = 0; i < n; i++) {
                out[i] = (float)(acc[i] * inv);
                acc[i] += add[i] - sub[i];
            }
        }
    });
    return o;
}

// Colour guided filter (He et al., 3x3 covariance): depth edges follow colour edges, so hair and
// glasses separate even where brightness alone does not change.
P guidedColor(const P& Ir, const P& Ig, const P& Ib, const P& p, int r, float eps) {
    const size_t n = p.d.size();
    auto mul = [&](const P& a, const P& b) {
        P o(a.w, a.h);
        for (size_t k = 0; k < n; k++) o.d[k] = a.d[k] * b.d[k];
        return o;
    };
    P mr = boxBlur(Ir, r), mg = boxBlur(Ig, r), mb = boxBlur(Ib, r), mp = boxBlur(p, r);
    P mrp = boxBlur(mul(Ir, p), r), mgp = boxBlur(mul(Ig, p), r), mbp = boxBlur(mul(Ib, p), r);
    P rr = boxBlur(mul(Ir, Ir), r), rg = boxBlur(mul(Ir, Ig), r), rb = boxBlur(mul(Ir, Ib), r);
    P gg = boxBlur(mul(Ig, Ig), r), gb = boxBlur(mul(Ig, Ib), r), bb = boxBlur(mul(Ib, Ib), r);
    P ar(p.w, p.h), ag(p.w, p.h), ab(p.w, p.h), b(p.w, p.h);
    pfor(p.h, [&](int y) {
        for (int x = 0; x < p.w; x++) {
            size_t k = (size_t)y * p.w + x;
            float cr = mrp.d[k] - mr.d[k] * mp.d[k], cg = mgp.d[k] - mg.d[k] * mp.d[k],
                  cb = mbp.d[k] - mb.d[k] * mp.d[k];
            float a11 = rr.d[k] - mr.d[k] * mr.d[k] + eps, a12 = rg.d[k] - mr.d[k] * mg.d[k],
                  a13 = rb.d[k] - mr.d[k] * mb.d[k];
            float a22 = gg.d[k] - mg.d[k] * mg.d[k] + eps, a23 = gb.d[k] - mg.d[k] * mb.d[k];
            float a33 = bb.d[k] - mb.d[k] * mb.d[k] + eps;
            float i11 = a22 * a33 - a23 * a23, i12 = a13 * a23 - a12 * a33, i13 = a12 * a23 - a13 * a22;
            float i22 = a11 * a33 - a13 * a13, i23 = a13 * a12 - a11 * a23, i33 = a11 * a22 - a12 * a12;
            float det = a11 * i11 + a12 * i12 + a13 * i13;
            det = std::fabs(det) < 1e-12f ? 1e-12f : det;
            float x1 = (i11 * cr + i12 * cg + i13 * cb) / det;
            float x2 = (i12 * cr + i22 * cg + i23 * cb) / det;
            float x3 = (i13 * cr + i23 * cg + i33 * cb) / det;
            ar.d[k] = x1;
            ag.d[k] = x2;
            ab.d[k] = x3;
            b.d[k] = mp.d[k] - x1 * mr.d[k] - x2 * mg.d[k] - x3 * mb.d[k];
        }
    });
    P mar = boxBlur(ar, r), mag = boxBlur(ag, r), mab = boxBlur(ab, r), mbb = boxBlur(b, r), q(p.w, p.h);
    for (size_t k = 0; k < n; k++) q.d[k] = mar.d[k] * Ir.d[k] + mag.d[k] * Ig.d[k] + mab.d[k] * Ib.d[k] + mbb.d[k];
    return q;
}

P gaussBlur(const P& s, float sigma) {
    int r = std::max(1, (int)std::ceil(sigma * 3));
    std::vector<float> k(2 * r + 1);
    float sum = 0;
    for (int i = -r; i <= r; i++) sum += k[i + r] = std::exp(-(i * i) / (2 * sigma * sigma));
    for (auto& v : k) v /= sum;
    P t(s.w, s.h), o(s.w, s.h);
    pfor(s.h, [&](int y) {
        for (int x = 0; x < s.w; x++) {
            float a = 0;
            for (int i = -r; i <= r; i++) a += k[i + r] * s.at(std::clamp(x + i, 0, s.w - 1), y);
            t.at(x, y) = a;
        }
    });
    pfor(s.h, [&](int y) {
        for (int x = 0; x < s.w; x++) {
            float a = 0;
            for (int i = -r; i <= r; i++) a += k[i + r] * t.at(x, std::clamp(y + i, 0, s.h - 1));
            o.at(x, y) = a;
        }
    });
    return o;
}

// Variable-radius blur by blending pre-blurred pyramid layers. Each layer is a normalized
// convolution weighted by the circle of confusion, so sharp subject pixels do not bleed
// into the blurred background around them.
void lensBlur(std::vector<P>& ch, const P& coc, float maxR) {
    int W = ch[0].w, H = ch[0].h;
    size_t nc = ch.size();
    P C(W, H);
    pfor(H, [&](int y) {
        for (int x = 0; x < W; x++)
            C.at(x, y) = coc.sample((x + 0.5f) * coc.w / W - 0.5f, (y + 0.5f) * coc.h / H - 0.5f);
    });
    const float fr[4] = {0.125f, 0.25f, 0.5f, 1.f};
    struct Layer {
        int f;
        std::vector<P> cw;
        P w;
    };
    // One pass over the full image builds CoC-weighted 2x2 sums; every coarser layer is summed from
    // those (its factor is a multiple of 2), so the 12 MP image is read once, not once per layer.
    const int base = 2;
    const int bw = (W + base - 1) / base, bh = (H + base - 1) / base;
    std::vector<P> s0(nc, P(bw, bh));
    P w0(bw, bh);
    pfor(bh, [&](int by) {
        for (int bx = 0; bx < bw; bx++) {
            float sw = 0, sc[4] = {0.f, 0.f, 0.f, 0.f};
            for (int y = by * base; y < std::min(H, (by + 1) * base); y++)
                for (int x = bx * base; x < std::min(W, (bx + 1) * base); x++) {
                    float wt = 0.02f + smooth(C.at(x, y) * 4.f);
                    sw += wt;
                    for (size_t c = 0; c < nc; c++) sc[c] += wt * ch[c].at(x, y);
                }
            w0.at(bx, by) = sw;
            for (size_t c = 0; c < nc; c++) s0[c].at(bx, by) = sc[c];
        }
    });
    auto sumBlocks = [](const P& src, int m) {
        P o((src.w + m - 1) / m, (src.h + m - 1) / m);
        pfor(o.h, [&](int y) {
            for (int x = 0; x < o.w; x++) {
                float a = 0;
                for (int j = y * m; j < std::min(src.h, (y + 1) * m); j++)
                    for (int i = x * m; i < std::min(src.w, (x + 1) * m); i++) a += src.at(i, j);
                o.at(x, y) = a;
            }
        });
        return o;
    };
    std::vector<Layer> layers;
    for (float q : fr) {
        float r = maxR * q;
        int m = std::max(1, (int)std::lround(r / 4.f / base));
        int f = base * m;
        Layer L{f, std::vector<P>(nc), m == 1 ? w0 : sumBlocks(w0, m)};
        for (size_t c = 0; c < nc; c++) L.cw[c] = m == 1 ? s0[c] : sumBlocks(s0[c], m);
        float sigma = std::max(0.6f, r / f / 2.f);
        L.w = gaussBlur(L.w, sigma);
        for (size_t c = 0; c < nc; c++) L.cw[c] = gaussBlur(L.cw[c], sigma);
        layers.push_back(std::move(L));
    }
    pfor(H, [&](int y) {
        std::vector<float> a(nc), b(nc);
        for (int x = 0; x < W; x++) {
            if (C.at(x, y) <= 0.f) continue;
            float rr = C.at(x, y);
            int k1 = 0;
            float lo = 0.f, hi = fr[0];
            if (rr >= fr[3]) {
                k1 = 4;
                lo = hi = 1.f;
            } else {
                while (k1 < 3 && rr > fr[k1]) k1++;
                lo = k1 == 0 ? 0.f : fr[k1 - 1];
                hi = fr[k1];
            }
            auto sampleLayer = [&](int k, std::vector<float>& out) {
                if (k == 0) {
                    for (size_t c = 0; c < nc; c++) out[c] = ch[c].at(x, y);
                    return;
                }
                const Layer& L = layers[k - 1];
                float fx = (x + 0.5f) / L.f - 0.5f, fy = (y + 0.5f) / L.f - 0.5f;
                float w = std::max(L.w.sample(fx, fy), 1e-6f);
                for (size_t c = 0; c < nc; c++) out[c] = L.cw[c].sample(fx, fy) / w;
            };
            if (k1 == 4) {
                sampleLayer(4, a);
                for (size_t c = 0; c < nc; c++) ch[c].at(x, y) = a[c];
                continue;
            }
            sampleLayer(k1, a);
            sampleLayer(k1 + 1, b);
            float u = hi > lo ? (rr - lo) / (hi - lo) : 1.f;
            for (size_t c = 0; c < nc; c++) ch[c].at(x, y) = a[c] + (b[c] - a[c]) * u;
        }
    });
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL Java_app_gpcam_NativePipeline_portrait(JNIEnv* env, jobject, jobject bmp,
                                                                            jobject gainBmp, jfloatArray jmask, jint mw,
                                                                            jint mh, jfloatArray jdepth, jint dw,
                                                                            jint dh, jfloatArray jsubject,
                                                                            jint subjectKind, jfloat strength) {
    auto t0 = std::chrono::steady_clock::now();
    auto since = [](std::chrono::steady_clock::time_point a) {
        return (long)std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - a)
            .count();
    };
    AndroidBitmapInfo info;
    void* px = nullptr;
    if (AndroidBitmap_getInfo(env, bmp, &info) != 0 || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888)
        return env->NewStringUTF("bad bitmap");
    if (!jdepth || dw < 16 || dh < 16) return env->NewStringUTF("portrait: no depth");
    const int W = (int)info.width, H = (int)info.height;
    const bool hasMask = jmask && mw > 0 && mh > 0;
    P depth(dw, dh), mask(hasMask ? mw : 1, hasMask ? mh : 1);
    env->GetFloatArrayRegion(jdepth, 0, dw * dh, depth.d.data());
    if (hasMask) env->GetFloatArrayRegion(jmask, 0, mw * mh, mask.d.data());
    {
        std::vector<float> sorted(depth.d);
        std::sort(sorted.begin(), sorted.end());
        float lo = sorted[sorted.size() / 100], hi = sorted[sorted.size() * 99 / 100];
        for (auto& v : depth.d) v = std::clamp((v - lo) / std::max(hi - lo, 1e-6f), 0.f, 1.f);
    }

    if (AndroidBitmap_lockPixels(env, bmp, &px) != 0) return env->NewStringUTF("lock failed");
    float lin[256];
    for (int i = 0; i < 256; i++) lin[i] = srgbDec(i / 255.f);

    const int gw = W / 4, gh = H / 4;
    P dq(gw, gh), mq(gw, gh), cR(gw, gh), cG(gw, gh), cB(gw, gh);
    pfor(gh, [&](int y) {
        for (int x = 0; x < gw; x++) {
            float sr = 0, sg = 0, sb = 0;
            for (int j = 0; j < 4; j++) {
                const uint8_t* row = static_cast<uint8_t*>(px) + (size_t)(y * 4 + j) * info.stride;
                for (int i = 0; i < 4; i++) {
                    const uint8_t* p = row + (x * 4 + i) * 4;
                    sr += p[0];
                    sg += p[1];
                    sb += p[2];
                }
            }
            cR.at(x, y) = sr / (16.f * 255.f);
            cG.at(x, y) = sg / (16.f * 255.f);
            cB.at(x, y) = sb / (16.f * 255.f);
            dq.at(x, y) = depth.sample((x + 0.5f) * dw / gw - 0.5f, (y + 0.5f) * dh / gh - 0.5f);
            mq.at(x, y) = hasMask ? mask.sample((x + 0.5f) * mw / gw - 0.5f, (y + 0.5f) * mh / gh - 0.5f) : 0.f;
        }
    });
    long msPrep = since(t0);
    auto tFill = std::chrono::steady_clock::now();
    // Depth and matte follow the photo's own colour edges (colour guided filter): the depth model
    // and the segmenter run at low resolution, the edges come from the full photo.
    P dr = guidedColor(cR, cG, cB, dq, std::max(4, gw / 120), 1e-3f);
    P mr(gw, gh);
    if (hasMask) {
        mr = guidedColor(cR, cG, cB, mq, std::max(2, gw / 300), 1e-4f);
        for (auto& v : mr.d) v = std::clamp((v - 0.15f) / 0.7f, 0.f, 1.f);
    }

    // Subject depth range: from the matte when there is one, otherwise the tap/face/centre region.
    float subj[4] = {0.4f, 0.4f, 0.6f, 0.6f};
    if (jsubject) env->GetFloatArrayRegion(jsubject, 0, 4, subj);
    std::vector<float> region;
    if (hasMask) {
        for (size_t k = 0; k < mr.d.size(); k++)
            if (mr.d[k] > 0.9f) region.push_back(dr.d[k]);
    }
    const bool matte = region.size() > mr.d.size() / 200;
    if (!matte) {
        region.clear();
        int x0 = std::clamp((int)(subj[0] * gw), 0, gw - 1), x1 = std::clamp((int)(subj[2] * gw), x0 + 1, gw);
        int y0 = std::clamp((int)(subj[1] * gh), 0, gh - 1), y1 = std::clamp((int)(subj[3] * gh), y0 + 1, gh);
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) region.push_back(dr.at(x, y));
    }
    std::sort(region.begin(), region.end());
    // Larger value = nearer. The subject spans [far, near]; blur starts behind its farthest part.
    float sFar = region[region.size() * (matte ? 10 : 40) / 100];
    float sNear = region[region.size() * (matte ? 95 : 80) / 100];
    const float fx = (subj[0] + subj[2]) / 2, fy = (subj[1] + subj[3]) / 2;

    P coc(gw, gh);
    const float tol = matte ? 0.02f : 0.05f, spread = 0.30f;
    for (size_t k = 0; k < coc.d.size(); k++) {
        float d = dr.d[k], c = 0;
        if (d < sFar - tol)
            c = smooth((sFar - tol - d) / spread);
        else if (matte && d > sNear + tol)
            c = 0.6f * smooth((d - sNear - tol) / spread);
        if (matte) {
            // Outside the subject everything is at least softly defocused (a wall right behind the
            // person still separates); inside the matte nothing is.
            c = std::max(c, 0.3f * (1.f - mr.d[k]));
            c *= 1.f - mr.d[k];
        }
        coc.d[k] = c;
    }
    coc = boxBlur(coc, 1);
    if (matte)
        for (size_t k = 0; k < coc.d.size(); k++)
            if (mr.d[k] >= 0.999f) coc.d[k] = 0.f;

    // The defocus is computed at half resolution (a blurred background has no detail a
    // full-resolution blur would keep) and blended into the full photo only where the CoC is
    // above zero; small CoCs fade from the original pixel to the blur.
    const int hw = (W + 1) / 2, hh = (H + 1) / 2;
    std::vector<P> ch(3, P(hw, hh));
    pfor(hh, [&](int y) {
        const uint8_t* r0 = static_cast<uint8_t*>(px) + (size_t)(2 * y) * info.stride;
        const uint8_t* r1 = static_cast<uint8_t*>(px) + (size_t)std::min(2 * y + 1, H - 1) * info.stride;
        for (int x = 0; x < hw; x++) {
            int x0 = 2 * x, x1 = std::min(2 * x + 1, W - 1);
            for (int c = 0; c < 3; c++)
                ch[c].at(x, y) =
                    0.25f * (lin[r0[x0 * 4 + c]] + lin[r0[x1 * 4 + c]] + lin[r1[x0 * 4 + c]] + lin[r1[x1 * 4 + c]]);
        }
    });
    float maxR = strength * W * 0.016f;
    long msFill = since(tFill);
    auto tBlur = std::chrono::steady_clock::now();
    lensBlur(ch, coc, maxR * 0.5f);
    long msBlur = since(tBlur);
    auto tGain = std::chrono::steady_clock::now();
    uint8_t enc[4096];
    for (int i = 0; i < 4096; i++) enc[i] = (uint8_t)std::clamp((int)(srgbEnc(i / 4095.f) * 255.f + 0.5f), 0, 255);
    std::atomic<long> written{0};
    pfor(H, [&](int y) {
        uint8_t* row = static_cast<uint8_t*>(px) + (size_t)y * info.stride;
        long n = 0;
        for (int x = 0; x < W; x++) {
            // Zero CoC: the pixel keeps exactly the bytes the camera produced.
            float c = coc.sample((x + 0.5f) * gw / W - 0.5f, (y + 0.5f) * gh / H - 0.5f);
            if (c <= 0.f) continue;
            float t = smooth(c / 0.12f);
            float hx = (x + 0.5f) * 0.5f - 0.5f, hy = (y + 0.5f) * 0.5f - 0.5f;
            uint8_t* p = row + x * 4;
            for (int k = 0; k < 3; k++) {
                float o = lin[p[k]];
                float v = o + (ch[k].sample(hx, hy) - o) * t;
                p[k] = enc[std::clamp((int)(v * 4095.f), 0, 4095)];
            }
            n++;
        }
        written += n;
    });
    AndroidBitmap_unlockPixels(env, bmp);
    ch.clear();
    int gmChannels = 0;
    if (gainBmp) {
        AndroidBitmapInfo gi;
        void* gp = nullptr;
        if (AndroidBitmap_getInfo(env, gainBmp, &gi) == 0 && AndroidBitmap_lockPixels(env, gainBmp, &gp) == 0) {
            int bpp =
                gi.format == ANDROID_BITMAP_FORMAT_A_8 ? 1 : (gi.format == ANDROID_BITMAP_FORMAT_RGBA_8888 ? 4 : 0);
            if (bpp) {
                gmChannels = bpp == 1 ? 1 : 3;
                int gW = (int)gi.width, gH = (int)gi.height;
                std::vector<P> g(gmChannels, P(gW, gH));
                for (int y = 0; y < gH; y++) {
                    const uint8_t* row = static_cast<uint8_t*>(gp) + (size_t)y * gi.stride;
                    for (int x = 0; x < gW; x++)
                        for (int c = 0; c < gmChannels; c++) g[c].at(x, y) = row[x * bpp + c] / 255.f;
                }
                lensBlur(g, coc, maxR * gW / W);
                for (int y = 0; y < gH; y++) {
                    uint8_t* row = static_cast<uint8_t*>(gp) + (size_t)y * gi.stride;
                    for (int x = 0; x < gW; x++)
                        for (int c = 0; c < gmChannels; c++)
                            row[x * bpp + c] = (uint8_t)std::clamp((int)(g[c].at(x, y) * 255.f + 0.5f), 0, 255);
                }
            }
            AndroidBitmap_unlockPixels(env, gainBmp);
        }
    }

    long msGain = since(tGain);
    long ms = since(t0);
    char buf[512];
    snprintf(buf, sizeof buf,
             "portrait %dx%d depth=%dx%d mask=%s subject=%s@%.2f,%.2f range=%.2f..%.2f changed=%.0f%% maxR=%.0fpx "
             "gainmapCh=%d %ldms [prep %ld fill %ld blur %ld gain+encode %ld]",
             W, H, dw, dh, matte ? "matte" : (hasMask ? "too-small" : "none"),
             subjectKind == 2 ? "tap" : (subjectKind == 1 ? "face" : "centre"), fx, fy, sFar, sNear,
             written.load() * 100.0 / ((double)W * H), maxR, gmChannels, ms, msPrep, msFill, msBlur, msGain);
    LOGI("%s", buf);
    return env->NewStringUTF(buf);
}
