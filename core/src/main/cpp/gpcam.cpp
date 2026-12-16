// GPCam native burst pipeline: HDR+-style align/merge on Bayer data, then finishing
// (shading, WB, demosaic, colour, exposure-fusion local tone map, contrast, sharpening,
// vibrance) and an Ultra HDR gain map. No AI, no Google code.
#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <thread>
#include <mutex>
#include <condition_variable>
#include <functional>
#include <cstring>
#include <vector>
#include <string>

#include "pool.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "GPCam", __VA_ARGS__)

namespace {

using Clock = std::chrono::steady_clock;
long ms(Clock::time_point a) {
    return (long)std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - a).count();
}

using gpcam::pfor;

struct Plane {
    int w = 0, h = 0;
    std::vector<float> d;
    Plane() = default;
    Plane(int w_, int h_) : w(w_), h(h_), d((size_t)w_ * h_) {}
    float& at(int x, int y) { return d[(size_t)y * w + x]; }
    float at(int x, int y) const { return d[(size_t)y * w + x]; }
};

Plane down(const Plane& s, int f) {
    Plane o(s.w / f, s.h / f);
    float inv = 1.f / (f * f);
    pfor(o.h, [&](int y) {
        for (int x = 0; x < o.w; x++) {
            float a = 0;
            for (int j = 0; j < f; j++)
                for (int i = 0; i < f; i++) a += s.at(x * f + i, y * f + j);
            o.at(x, y) = a * inv;
        }
    });
    return o;
}

float tileCost(const Plane& a, const Plane& b, int x0, int y0, int size, int dx, int dy) {
    float s = 0;
    int n = 0;
    int ys = std::max(y0, std::max(0, -dy)), ye = std::min(y0 + size, std::min(a.h, a.h - dy));
    int xs = std::max(x0, std::max(0, -dx)), xe = std::min(x0 + size, std::min(a.w, a.w - dx));
    for (int y = ys; y < ye; y++) {
        const float* pa = &a.d[(size_t)y * a.w];
        const float* pb = &b.d[(size_t)(y + dy) * b.w + dx];
        for (int x = xs; x < xe; x++) s += std::fabs(pa[x] - pb[x]);
        n += std::max(0, xe - xs);
    }
    return n < size * size / 4 ? 1e30f : s / n;
}

struct Grid {
    int nx, ny, size, step, origin;
    std::vector<int> off;
    std::vector<float> cost;
};

// One pyramid level of the coarse-to-fine tile search. prior() returns the offset predicted
// by the coarser level for a tile centre, already scaled to this level.
template <class P>
Grid alignLevel(const Plane& r, const Plane& a, int size, int step, int origin, int search, P prior) {
    Grid g;
    g.size = size;
    g.step = step;
    g.origin = origin;
    g.nx = (r.w - origin + step - 1) / step;
    g.ny = (r.h - origin + step - 1) / step;
    g.off.assign(g.nx * g.ny * 2, 0);
    g.cost.assign(g.nx * g.ny, 0);
    pfor(g.ny, [&](int ty) {
        for (int tx = 0; tx < g.nx; tx++) {
            int x0 = origin + tx * step, y0 = origin + ty * step;
            int px, py;
            prior(x0 + size / 2, y0 + size / 2, px, py);
            float best = tileCost(r, a, x0, y0, size, px, py);
            int bx = px, by = py;
            for (int dy = py - search; dy <= py + search; dy++)
                for (int dx = px - search; dx <= px + search; dx++) {
                    float c = tileCost(r, a, x0, y0, size, dx, dy);
                    if (c < best) {
                        best = c;
                        bx = dx;
                        by = dy;
                    }
                }
            int t = ty * g.nx + tx;
            g.off[t * 2] = bx;
            g.off[t * 2 + 1] = by;
            g.cost[t] = best;
        }
    });
    return g;
}

void lookup(const Grid& g, int cx, int cy, int scale, int& ox, int& oy) {
    int tx = std::clamp((cx - g.origin) / g.step, 0, g.nx - 1);
    int ty = std::clamp((cy - g.origin) / g.step, 0, g.ny - 1);
    int t = ty * g.nx + tx;
    ox = g.off[t * 2] * scale;
    oy = g.off[t * 2 + 1] * scale;
}

inline float srgbEnc(float v) {
    v = std::clamp(v, 0.f, 1.f);
    return v <= 0.0031308f ? v * 12.92f : 1.055f * std::pow(v, 1.f / 2.4f) - 0.055f;
}
inline float srgbDec(float v) {
    v = std::clamp(v, 0.f, 1.f);
    return v <= 0.04045f ? v / 12.92f : std::pow((v + 0.055f) / 1.055f, 2.4f);
}

// Lookup tables with linear interpolation: the per-pixel pow/exp calls were most of the finish time.
struct Lut {
    std::vector<float> t;
    float scale;
    template <class F>
    Lut(int n, F f) : t(n + 1), scale((float)n) {
        for (int i = 0; i <= n; i++) t[i] = f(i / (float)n);
    }
    float operator()(float v) const {
        float p = std::clamp(v, 0.f, 1.f) * scale;
        int i = std::min((int)p, (int)scale - 1);
        float f = p - i;
        return t[i] + (t[i + 1] - t[i]) * f;
    }
};
const Lut& encLut() {
    static Lut l(16384, srgbEnc);
    return l;
}
const Lut& decLut() {
    static Lut l(4096, srgbDec);
    return l;
}
const Lut& wLut() {
    static Lut l(1024, [](float v) {
        float d = v - 0.5f;
        return std::exp(-d * d / (2 * 0.2f * 0.2f)) + 1e-6f;
    });
    return l;
}

const Lut& expNeg() {
    static Lut l(4096, [](float v) { return std::exp(-v * 16.f); });
    return l;
}
inline float wExp(float x) { return x >= 16.f ? 0.f : expNeg()(x * (1.f / 16.f)); }

// Chroma denoise at half resolution, guided by luma and chroma so real colour edges stay sharp.
void chromaDenoise(const Plane& yq, Plane& cb, Plane& cr, float sY, float sC) {
    float ws[25];
    for (int j = -2; j <= 2; j++)
        for (int i = -2; i <= 2; i++) ws[(j + 2) * 5 + i + 2] = std::exp(-(i * i + j * j) / (2 * 1.5f * 1.5f));
    float iy = 1.f / (2 * sY * sY), ic = 1.f / (2 * sC * sC);
    Plane ob(cb.w, cb.h), orr(cr.w, cr.h);
    pfor(cb.h, [&](int y) {
        for (int x = 0; x < cb.w; x++) {
            float y0 = yq.at(x, y), b0 = cb.at(x, y), r0 = cr.at(x, y), ab = 0, ar = 0, n = 0;
            for (int j = -2; j <= 2; j++) {
                int yy = std::clamp(y + j, 0, cb.h - 1);
                for (int i = -2; i <= 2; i++) {
                    int xx = std::clamp(x + i, 0, cb.w - 1);
                    float dy = yq.at(xx, yy) - y0, db = cb.at(xx, yy) - b0, dr = cr.at(xx, yy) - r0;
                    float wgt = ws[(j + 2) * 5 + i + 2] * wExp(dy * dy * iy + (db * db + dr * dr) * ic);
                    ab += wgt * cb.at(xx, yy);
                    ar += wgt * cr.at(xx, yy);
                    n += wgt;
                }
            }
            ob.at(x, y) = ab / n;
            orr.at(x, y) = ar / n;
        }
    });
    cb = std::move(ob);
    cr = std::move(orr);
}

Plane half(const Plane& s) {
    Plane o((s.w + 1) / 2, (s.h + 1) / 2);
    pfor(o.h, [&](int y) {
        for (int x = 0; x < o.w; x++) {
            int x0 = std::min(2 * x, s.w - 1), x1 = std::min(2 * x + 1, s.w - 1);
            int y0 = std::min(2 * y, s.h - 1), y1 = std::min(2 * y + 1, s.h - 1);
            o.at(x, y) = 0.25f * (s.at(x0, y0) + s.at(x1, y0) + s.at(x0, y1) + s.at(x1, y1));
        }
    });
    return o;
}

Plane upTo(const Plane& s, int w, int h) {
    Plane o(w, h);
    pfor(h, [&](int y) {
        float fy = std::clamp((y + 0.5f) * 0.5f - 0.5f, 0.f, s.h - 1.f);
        int y0 = (int)fy, y1 = std::min(y0 + 1, s.h - 1);
        float wy = fy - y0;
        for (int x = 0; x < w; x++) {
            float fx = std::clamp((x + 0.5f) * 0.5f - 0.5f, 0.f, s.w - 1.f);
            int x0 = (int)fx, x1 = std::min(x0 + 1, s.w - 1);
            float wx = fx - x0;
            o.at(x, y) = (s.at(x0, y0) * (1 - wx) + s.at(x1, y0) * wx) * (1 - wy) +
                         (s.at(x0, y1) * (1 - wx) + s.at(x1, y1) * wx) * wy;
        }
    });
    return o;
}

// Mertens exposure fusion of n display-domain exposures through Laplacian pyramids.
Plane fuse(std::vector<Plane>& ex, std::vector<Plane>& wt, int levels) {
    int w = ex[0].w, h = ex[0].h;
    size_t n = ex.size();
    pfor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            float s = 1e-12f;
            for (size_t i = 0; i < n; i++) s += wt[i].at(x, y);
            for (size_t i = 0; i < n; i++) wt[i].at(x, y) /= s;
        }
    });
    std::vector<Plane> out(levels);
    for (size_t i = 0; i < n; i++) {
        Plane g = std::move(ex[i]);
        Plane wg = std::move(wt[i]);
        for (int l = 0; l < levels; l++) {
            Plane lap;
            Plane gNext;
            if (l < levels - 1) {
                gNext = half(g);
                Plane up = upTo(gNext, g.w, g.h);
                lap = std::move(g);
                for (size_t k = 0; k < lap.d.size(); k++) lap.d[k] -= up.d[k];
            } else {
                lap = std::move(g);
            }
            if (out[l].d.empty()) out[l] = Plane(lap.w, lap.h);
            for (size_t k = 0; k < lap.d.size(); k++) out[l].d[k] += wg.d[k] * lap.d[k];
            if (l < levels - 1) {
                g = std::move(gNext);
                wg = half(wg);
            }
        }
    }
    Plane acc = std::move(out[levels - 1]);
    for (int l = levels - 2; l >= 0; l--) {
        Plane up = upTo(acc, out[l].w, out[l].h);
        for (size_t k = 0; k < up.d.size(); k++) up.d[k] += out[l].d[k];
        acc = std::move(up);
    }
    return acc;
}

// Box mean over a (2r+1)^2 window, edges clamped: separable running sums.
static void boxMean(const float* s, float* o, float* tmp, int w, int h, int r) {
    const float inv = 1.f / (2 * r + 1);
    for (int y = 0; y < h; y++) {
        const float* row = s + (size_t)y * w;
        float* t = tmp + (size_t)y * w;
        float acc = 0;
        for (int i = -r; i <= r; i++) acc += row[std::clamp(i, 0, w - 1)];
        for (int x = 0; x < w; x++) {
            t[x] = acc * inv;
            acc += row[std::min(x + r + 1, w - 1)] - row[std::max(x - r, 0)];
        }
    }
    // Vertical pass row by row (a running sum per column): walking down each column jumped a whole row
    // in memory per step, a cache miss each, and the denoise took 2.1 s of the Pixel's 5 s (2026-12-15).
    std::vector<float> acc(w, 0.f);
    for (int i = -r; i <= r; i++) {
        const float* t = tmp + (size_t)std::clamp(i, 0, h - 1) * w;
        for (int x = 0; x < w; x++) acc[x] += t[x];
    }
    for (int y = 0; y < h; y++) {
        float* out = o + (size_t)y * w;
        const float* add = tmp + (size_t)std::min(y + r + 1, h - 1) * w;
        const float* sub = tmp + (size_t)std::max(y - r, 0) * w;
        for (int x = 0; x < w; x++) {
            out[x] = acc[x] * inv;
            acc[x] += add[x] - sub[x];
        }
    }
}

// Edge-preserving smoothing (guided filter, He, Sun & Tang 2013, the plane as its own guide): where the
// local variance is well under eps (flat, only noise) the window is averaged, where it is above
// (edges, texture) the pixel is kept. Run in strips so memory stays small.
static constexpr int NOISE_BANDS = 16;
static void guidedSelf(Plane& p, int r, float eps, const std::vector<float>* band = nullptr, float kb = 0.f,
                       const Plane* scale = nullptr) {
    if ((band == nullptr && eps <= 1e-6f) || r < 1 || p.w < 2 * r + 1 || p.h < 2 * r + 1) return;
    const int S = 64, m = 2 * r;
    const int ns = (p.h + S - 1) / S;
    Plane out(p.w, p.h);
    pfor(ns, [&](int si) {
        const int w = p.w, y0 = si * S, y1 = std::min(p.h, y0 + S);
        const int a0 = std::max(0, y0 - m), a1 = std::min(p.h, y1 + m), hh = a1 - a0;
        const size_t n = (size_t)w * hh;
        std::vector<float> I(p.d.begin() + (size_t)a0 * w, p.d.begin() + (size_t)a1 * w);
        std::vector<float> sq(n), mI(n), mII(n), tmp(n);
        for (size_t k = 0; k < n; k++) sq[k] = I[k] * I[k];
        boxMean(I.data(), mI.data(), tmp.data(), w, hh, r);
        boxMean(sq.data(), mII.data(), tmp.data(), w, hh, r);
        for (size_t k = 0; k < n; k++) {
            const float var = std::max(mII[k] - mI[k] * mI[k], 0.f);
            float e = eps;
            if (band != nullptr) {
                const float sb = (*band)[std::clamp((int)(mI[k] * NOISE_BANDS / 256.f), 0, NOISE_BANDS - 1)];
                e = std::max(kb * sb * kb * sb, 1e-6f);
            }
            if (scale != nullptr) e *= scale->d[(size_t)a0 * w + k];
            const float a = var / (var + e);
            mII[k] = a;
            mI[k] = mI[k] - a * mI[k];
        }
        boxMean(mII.data(), sq.data(), tmp.data(), w, hh, r);
        boxMean(mI.data(), mII.data(), tmp.data(), w, hh, r);
        for (int y = y0; y < y1; y++)
            for (int x = 0; x < w; x++) {
                const size_t k = (size_t)(y - a0) * w + x;
                out.d[(size_t)y * w + x] = sq[k] * I[k] + mII[k];
            }
    });
    p.d.swap(out.d);
}

// Noise left in a plane, measured on the plane itself: robust (median) deviation of each sample from
// the mean of its 4 neighbours, scaled to the sigma of white noise.
static float noiseOf(const Plane& p) {
    std::vector<float> d;
    for (int y = 1; y + 1 < p.h; y += 5)
        for (int x = 1 + (y % 3); x + 1 < p.w; x += 7)
            d.push_back(
                std::fabs(p.at(x, y) - 0.25f * (p.at(x - 1, y) + p.at(x + 1, y) + p.at(x, y - 1) + p.at(x, y + 1))));
    if (d.size() < 100) return 0.f;
    std::nth_element(d.begin(), d.begin() + d.size() / 2, d.end());
    return 1.4826f * d[d.size() / 2] / 1.118f;
}

// Noise per brightness band of a 0..255 plane: shot noise grows with the light, so one number for the
// whole picture is too weak where it is bright and too strong where it is dark (2026-12-15 Poco: the
// lit wall kept its grain). Same robust neighbour measure, per band; empty bands take the nearest.
static std::vector<float> noiseByBand(const Plane& p) {
    std::vector<std::vector<float>> d(NOISE_BANDS);
    for (int y = 1; y + 1 < p.h; y += 3)
        for (int x = 1 + (y % 3); x + 1 < p.w; x += 4) {
            const float m = 0.25f * (p.at(x - 1, y) + p.at(x + 1, y) + p.at(x, y - 1) + p.at(x, y + 1));
            d[std::clamp((int)(m * NOISE_BANDS / 256.f), 0, NOISE_BANDS - 1)].push_back(std::fabs(p.at(x, y) - m));
        }
    std::vector<float> s(NOISE_BANDS, -1.f);
    for (int b = 0; b < NOISE_BANDS; b++)
        if (d[b].size() >= 200) {
            std::nth_element(d[b].begin(), d[b].begin() + d[b].size() / 2, d[b].end());
            s[b] = 1.4826f * d[b][d[b].size() / 2] / 1.118f;
        }
    for (int b = 0; b < NOISE_BANDS; b++)
        if (s[b] < 0.f)
            for (int dd = 1; dd < NOISE_BANDS; dd++) {
                if (b - dd >= 0 && s[b - dd] >= 0.f) {
                    s[b] = s[b - dd];
                    break;
                }
                if (b + dd < NOISE_BANDS && s[b + dd] >= 0.f) {
                    s[b] = s[b + dd];
                    break;
                }
            }
    for (float& v : s) v = std::max(v, 0.f);
    return s;
}

// Two scales: an ISP leaves its noise partly in blotches a few pixels wide, which the neighbour
// measure on the full plane barely sees. The half-size plane is measured and smoothed the same way
// and only its correction is added back, then the full plane takes the fine grain. Returns the noise
// measured on [fine, coarse].
static std::pair<float, float> denoiseTwoScale(Plane& p, int r, float k, bool byBand = false,
                                               const Plane* scale = nullptr) {
    Plane lo = half(p);
    const float nc = noiseOf(lo);
    Plane ld = lo;
    Plane scaleLo;
    if (scale != nullptr) scaleLo = half(*scale);
    const Plane* sl = scale != nullptr ? &scaleLo : nullptr;
    if (byBand) {
        const auto bc = noiseByBand(lo);
        guidedSelf(ld, r, 0.f, &bc, k, sl);
    } else
        guidedSelf(ld, r, (k * nc) * (k * nc), nullptr, 0.f, sl);
    for (size_t i = 0; i < ld.d.size(); i++) ld.d[i] -= lo.d[i];
    Plane().d.swap(lo.d);
    Plane up = upTo(ld, p.w, p.h);
    for (size_t i = 0; i < p.d.size(); i++) p.d[i] += up.d[i];
    Plane().d.swap(up.d);
    const float nf = noiseOf(p);
    if (byBand) {
        const auto bf = noiseByBand(p);
        guidedSelf(p, r, 0.f, &bf, k, scale);
    } else
        guidedSelf(p, r, (k * nf) * (k * nf), nullptr, 0.f, scale);
    return {nf, nc};
}

Plane blur(const Plane& s) {
    const float k[5] = {0.0625f, 0.25f, 0.375f, 0.25f, 0.0625f};
    Plane t(s.w, s.h), o(s.w, s.h);
    pfor(s.h, [&](int y) {
        for (int x = 0; x < s.w; x++) {
            float a = 0;
            for (int i = -2; i <= 2; i++) a += k[i + 2] * s.at(std::clamp(x + i, 0, s.w - 1), y);
            t.at(x, y) = a;
        }
    });
    pfor(s.h, [&](int y) {
        for (int x = 0; x < s.w; x++) {
            float a = 0;
            for (int i = -2; i <= 2; i++) a += k[i + 2] * t.at(x, std::clamp(y + i, 0, s.h - 1));
            o.at(x, y) = a;
        }
    });
    return o;
}

// Noise level function of one band: sigma^2 = a*Y + b (shot + read noise after merge, demosaic and
// colour matrix), Y = linear scene luma. Measured on each photo, so it fits any sensor and burst size.
struct Nlf {
    float a = 0.f, b = 1e-6f;
    float sigma(float y) const { return std::sqrt(std::max(a * std::max(y, 0.f) + b, 1e-12f)); }
};

// Fits the NLF of a band from the lower envelope of its amplitude in log-brightness bins: the 20th
// percentile of |band| in a bin is set by the flat (noise-only) pixels, texture only adds to the top.
Nlf fitNlf(const Plane& band, const Plane& bright, int stride) {
    constexpr int NB = 20;
    std::vector<std::vector<float>> amp(NB);
    std::vector<double> ysum(NB, 0.0);
    for (int y = 0; y < band.h; y += stride)
        for (int x = 0; x < band.w; x += stride) {
            float yy = bright.at(x, y);
            if (yy <= 1e-4f || yy >= 0.9f) continue;
            int bi = std::clamp((int)((std::log10(yy) + 4.f) / 4.f * NB), 0, NB - 1);
            amp[bi].push_back(std::fabs(band.at(x, y)));
            ysum[bi] += yy;
        }
    double sw = 0, swy = 0, sws = 0, swyy = 0, swys = 0;
    int used = 0;
    for (int i = 0; i < NB; i++) {
        auto& v = amp[i];
        if (v.size() < 400) continue;
        size_t k = v.size() / 5;
        std::nth_element(v.begin(), v.begin() + k, v.end());
        double sg = v[k] / 0.2533, ym = ysum[i] / v.size();
        if (sg <= 0 || ym < 2 * sg) continue;
        double s2 = sg * sg, wgt = (double)v.size() / (s2 * s2);
        sw += wgt;
        swy += wgt * ym;
        sws += wgt * s2;
        swyy += wgt * ym * ym;
        swys += wgt * ym * s2;
        used++;
    }
    Nlf n;
    if (used == 0) return n;
    double det = sw * swyy - swy * swy;
    double a = used >= 2 && det > 0 ? (sw * swys - swy * sws) / det : 0.0;
    double b = used >= 2 && det > 0 ? (sws - a * swy) / sw : sws / sw;
    if (a < 0) {
        a = 0;
        b = sws / sw;
    }
    if (b < 0) {
        b = 0;
        a = swyy > 0 ? swys / swyy : 0;
    }
    n.a = (float)a;
    n.b = (float)std::max(b, 1e-12);
    return n;
}

// Noise-model-driven multi-scale luma denoise. s = display-domain luma, y = linear luma, jac =
// d(display)/d(linear) per pixel (the tone map lifts shadows, so their noise grows with it).
// Each Laplacian band is shrunk by a local Wiener gain: keep what its local energy holds above
// k * (expected noise)^2. Edges and texture carry energy far above the noise and pass untouched.
Plane denoiseBands(Plane s, const Plane& y, const Plane& jac, const std::vector<Nlf>& nlf, size_t l, const float* k2,
                   float floor0) {
    if (l + 1 >= nlf.size() || s.w < 16 || s.h < 16) return s;
    const int w = s.w, h = s.h;
    Plane gs = half(s);
    {
        Plane up = upTo(gs, w, h);
        for (size_t i = 0; i < s.d.size(); i++) s.d[i] -= up.d[i];
    }
    Plane out;
    {
        Plane gy = half(y), gj = half(jac);
        out = upTo(denoiseBands(std::move(gs), gy, gj, nlf, l + 1, k2, floor0), w, h);
    }
    const Nlf n = nlf[l];
    const float kk = k2[std::min<size_t>(l, 3)], fl = l == 0 ? floor0 : 0.f;
    pfor(h, [&](int yy) {
        int y0 = std::max(yy - 1, 0), y1 = std::min(yy + 1, h - 1);
        for (int x = 0; x < w; x++) {
            int x0 = std::max(x - 1, 0), x1 = std::min(x + 1, w - 1);
            float e = 0.f;
            for (int j = y0; j <= y1; j++)
                for (int i = x0; i <= x1; i++) {
                    float c = s.at(i, j);
                    e += c * c;
                }
            e /= (float)((y1 - y0 + 1) * (x1 - x0 + 1));
            float sg = jac.at(x, yy) * n.sigma(y.at(x, yy));
            float g = e > 1e-20f ? std::max(e - kk * sg * sg, 0.f) / e : 0.f;
            g = fl + (1.f - fl) * g;
            out.at(x, yy) += g * s.at(x, yy);
        }
    });
    return out;
}

// AgX (Troy Sobotka; Blender 4.0, 2023): a natural filmic view transform. Scene-linear Rec.709 in,
// display-encoded out. Log2 encoding over 16.5 stops, a sigmoid, and "inset" primaries so hues do not
// skew and bright colours roll off to white the way film does. Polynomial fit of the sigmoid from
// the "Minimal AgX" implementation (mean squared error 3.7e-6).
constexpr float AGX_MIN_EV = -12.47393f, AGX_MAX_EV = 4.026069f, AGX_RANGE = AGX_MAX_EV - AGX_MIN_EV;
inline float agxPoly(float x) {
    float x2 = x * x, x4 = x2 * x2;
    return 15.5f * x4 * x2 - 40.14f * x4 * x + 31.96f * x4 - 6.868f * x2 * x + 0.4298f * x2 + 0.1191f * x - 0.00232f;
}
inline float agxPolyD(float x) {
    float x2 = x * x, x4 = x2 * x2;
    return 93.f * x4 * x - 200.7f * x4 + 127.84f * x2 * x - 20.604f * x2 + 0.8596f * x + 0.1191f;
}
inline float agxNorm(float v) {
    return (std::clamp(std::log2(std::max(v, 1e-12f)), AGX_MIN_EV, AGX_MAX_EV) - AGX_MIN_EV) / AGX_RANGE;
}
// The AgX curve on luminance only, and its inverse: the domain where luma is denoised and sharpened.
inline float agxCurve(float v) { return agxPoly(agxNorm(v)); }
struct AgxInverse {
    std::vector<float> t;
    AgxInverse() : t(4097) {
        int j = 0;
        for (int i = 0; i <= 4096; i++) {
            float d = i / 4096.f;
            while (j < 4096 && agxPoly((j + 1) / 4096.f) < d) j++;
            float a = agxPoly(j / 4096.f), b = agxPoly(std::min(j + 1, 4096) / 4096.f);
            float n = (j + (b > a ? std::clamp((d - a) / (b - a), 0.f, 1.f) : 0.f)) / 4096.f;
            t[i] = std::exp2(n * AGX_RANGE + AGX_MIN_EV);
        }
    }
    float operator()(float d) const {
        float p = std::clamp(d, 0.f, 1.f) * 4096.f;
        int i = std::min((int)p, 4095);
        float f = p - i;
        return t[i] + (t[i + 1] - t[i]) * f;
    }
};
inline void agxRgb(float& r, float& g, float& b) {
    float ir = 0.842479062f * r + 0.0784336f * g + 0.0792237451f * b;
    float ig = 0.0423282423f * r + 0.878468636f * g + 0.0791661275f * b;
    float ib = 0.0423756549f * r + 0.0784336f * g + 0.879142974f * b;
    ir = agxPoly(agxNorm(ir));
    ig = agxPoly(agxNorm(ig));
    ib = agxPoly(agxNorm(ib));
    r = 1.19687901f * ir - 0.0980208811f * ig - 0.0990297441f * ib;
    g = -0.0528968518f * ir + 1.15190313f * ig - 0.0989611768f * ib;
    b = -0.0529716355f * ir - 0.0980434501f * ig + 1.15107367f * ib;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL Java_app_gpcam_NativePipeline_process(
    JNIEnv* env, jobject, jlongArray jframes, jint w, jint h, jint ref, jfloatArray jnorm, jfloatArray jnoise,
    jfloatArray jgains, jfloatArray jccm, jfloatArray jshade, jint sCols, jint sRows, jint rx, jint ry, jfloat exposure,
    jfloat blurPx, jfloat ev100, jintArray jpixels, jbyteArray jgm, jint gmStep, jfloat rmax) {
    auto t0 = Clock::now();
    const int nf = env->GetArrayLength(jframes);
    std::vector<jlong> handles(nf);
    env->GetLongArrayRegion(jframes, 0, nf, handles.data());
    std::vector<const uint16_t*> raw(nf);
    for (int f = 0; f < nf; f++) raw[f] = reinterpret_cast<const uint16_t*>(handles[f]);
    std::vector<float> norm(nf * 8), noise(8), gains(4), ccm(9), shade(4 * sCols * sRows);
    env->GetFloatArrayRegion(jnorm, 0, nf * 8, norm.data());
    env->GetFloatArrayRegion(jnoise, 0, 8, noise.data());
    env->GetFloatArrayRegion(jgains, 0, 4, gains.data());
    env->GetFloatArrayRegion(jccm, 0, 9, ccm.data());
    env->GetFloatArrayRegion(jshade, 0, 4 * sCols * sRows, shade.data());
    auto nv = [&](int f, int p, int v) { return (v - norm[f * 8 + p]) * norm[f * 8 + 4 + p]; };

    const int gw = w / 2, gh = h / 2;
    std::vector<Plane> g0(nf), g1(nf), g2(nf);
    for (int f = 0; f < nf; f++) {
        g0[f] = Plane(gw, gh);
        pfor(gh, [&](int y) {
            const uint16_t* r0 = raw[f] + (size_t)(2 * y) * w;
            const uint16_t* r1 = r0 + w;
            for (int x = 0; x < gw; x++)
                g0[f].at(x, y) = 0.25f * (nv(f, 0, r0[2 * x]) + nv(f, 1, r0[2 * x + 1]) + nv(f, 2, r1[2 * x]) +
                                          nv(f, 3, r1[2 * x + 1]));
        });
        g1[f] = down(g0[f], 4);
        g2[f] = down(g1[f], 4);
    }
    auto tGray = ms(t0);

    // Alignment: L2 (1/16 of gray) -> L1 (1/4) -> L0 overlapping 16px tiles at 8px step.
    const int TS = 16, ST = 8;
    std::vector<Grid> grids(nf);
    std::vector<std::vector<float>> tileW(nf);
    const float nsG = (noise[0] + noise[1] + noise[2] + noise[3]) / 4,
                noG = (noise[4] + noise[5] + noise[6] + noise[7]) / 4;
    for (int f = 0; f < nf; f++) {
        if (f == ref) continue;
        Grid a2 = alignLevel(g2[ref], g2[f], 8, 8, 0, 4, [](int, int, int& x, int& y) { x = y = 0; });
        Grid a1 = alignLevel(g1[ref], g1[f], 8, 8, 0, 4,
                             [&](int cx, int cy, int& x, int& y) { lookup(a2, cx / 4, cy / 4, 4, x, y); });
        grids[f] = alignLevel(g0[ref], g0[f], TS, ST, -ST, 2,
                              [&](int cx, int cy, int& x, int& y) { lookup(a1, cx / 4, cy / 4, 4, x, y); });
        Grid& g = grids[f];
        tileW[f].assign(g.nx * g.ny, 0.f);
        double mean = 0;
        int maxOff = 0;
        for (int t = 0; t < g.nx * g.ny; t++) {
            int x0 = std::max(0, g.origin + (t % g.nx) * ST), y0 = std::max(0, g.origin + (t / g.nx) * ST);
            float m = std::max(0.f, g0[ref].at(std::min(x0 + TS / 2, gw - 1), std::min(y0 + TS / 2, gh - 1)));
            float nExp = 1.128f * std::sqrt(nsG * m + noG) * 0.5f;
            tileW[f][t] = std::clamp(1.f - (g.cost[t] - 1.5f * nExp) / (3.f * nExp), 0.f, 1.f);
            mean += tileW[f][t];
            maxOff = std::max(maxOff, std::max(std::abs(g.off[t * 2]), std::abs(g.off[t * 2 + 1])));
        }
        LOGI("native align frame=%d tileWeight=%.2f maxOffGray=%d", f, mean / (g.nx * g.ny), maxOff);
    }
    g1.clear();
    g2.clear();
    auto tAlign = ms(t0);

    // Merge: overlapping raised-cosine tiles in Bayer space (32px, 16px step) so tile edges never show.
    std::vector<float> m((size_t)w * h, 0.f);
    std::vector<float> effW;
    {
        const int RT = TS * 2, RS = ST * 2;
        float win[RT];
        for (int i = 0; i < RT; i++) win[i] = 0.5f - 0.5f * std::cos(2.f * (float)M_PI * (i + 0.5f) / RT);
        const Grid* gg = nullptr;
        for (int f = 0; f < nf; f++)
            if (f != ref) {
                gg = &grids[f];
                break;
            }
        int nx = gg ? gg->nx : (gw + ST - 1) / ST + 1, ny = gg ? gg->ny : (gh + ST - 1) / ST + 1;
        const float c = 8.f;
        effW.assign((size_t)nx * ny, -1.f);
        for (int parity = 0; parity < 2; parity++) {
            pfor((ny + 1 - parity) / 2, [&](int k) {
                int ty = k * 2 + parity;
                for (int tx = 0; tx < nx; tx++) {
                    int t = ty * nx + tx;
                    int x0 = -RS + tx * RS, y0 = -RS + ty * RS;
                    for (int j = 0; j < RT; j++) {
                        int y = y0 + j;
                        if (y < 0 || y >= h) continue;
                        for (int i = 0; i < RT; i++) {
                            int x = x0 + i;
                            if (x < 0 || x >= w) continue;
                            int p = ((y & 1) << 1) | (x & 1);
                            float vr = nv(ref, p, raw[ref][(size_t)y * w + x]);
                            float sig2 = 2.f * (noise[p] * std::max(vr, 0.f) + noise[4 + p]);
                            float sum = vr, ws = 1.f;
                            for (int f = 0; f < nf; f++) {
                                if (f == ref) continue;
                                float wt = tileW[f][t];
                                if (wt <= 0.f) continue;
                                int ax = x + 2 * grids[f].off[t * 2], ay = y + 2 * grids[f].off[t * 2 + 1];
                                if (ax < 0 || ax >= w || ay < 0 || ay >= h) continue;
                                float va = nv(f, p, raw[f][(size_t)ay * w + ax]);
                                float d = va - vr;
                                float wp = wt * c * sig2 / (c * sig2 + d * d);
                                sum += wp * va;
                                ws += wp;
                            }
                            m[(size_t)y * w + x] += win[i] * win[j] * (sum / ws);
                            if (i == RT / 2 && j == RT / 2 && p == 0) effW[t] = ws;
                        }
                    }
                }
            });
        }
    }
    g0.clear();
    {
        std::vector<float> e;
        for (float v : effW)
            if (v >= 0.f) e.push_back(v);
        if (!e.empty()) {
            std::sort(e.begin(), e.end());
            double mean = 0;
            for (float v : e) mean += v;
            mean /= e.size();
            LOGI("native merge effective frames mean=%.2f p10=%.2f p50=%.2f p90=%.2f of %d (red px at tile centres)",
                 mean, e[e.size() / 10], e[e.size() / 2], e[e.size() * 9 / 10], nf);
        }
    }

    // Row and column banding: the read-out adds a small offset to whole rows (and columns) that the
    // merge can't average away when it repeats frame to frame, and in dim light it shows as lines.
    // Estimate it per Bayer row/column as the median difference to the same-colour neighbours, and
    // clamp it to half the read noise, so a real edge is never moved more than the noise already does.
    float bandRow = 0, bandCol = 0;
    {
        float rn = 0;
        for (int p = 0; p < 4; p++) rn += std::sqrt(std::max(noise[4 + p], 0.f));
        const float lim = 0.5f * rn / 4;
        auto median = [](std::vector<float>& d) {
            if (d.empty()) return 0.f;
            auto mid = d.begin() + d.size() / 2;
            std::nth_element(d.begin(), mid, d.end());
            return *mid;
        };
        for (int pass = 0; pass < 2; pass++) {
            std::vector<float> off((size_t)h * 2, 0.f);
            pfor(h, [&](int y) {
                if (y < 4 || y >= h - 4) return;
                std::vector<float> d;
                d.reserve(w / 2 + 1);
                for (int px = 0; px < 2; px++) {
                    d.clear();
                    for (int x = px; x < w; x += 2) {
                        const float* c = &m[(size_t)y * w + x];
                        d.push_back(c[0] - 0.25f * (c[-2 * w] + c[2 * w] + c[-4 * w] + c[4 * w]));
                    }
                    off[(size_t)y * 2 + px] = std::clamp(median(d), -lim, lim);
                }
            });
            pfor(h, [&](int y) {
                for (int x = 0; x < w; x++) m[(size_t)y * w + x] -= off[(size_t)y * 2 + (x & 1)];
            });
            std::vector<float> offC((size_t)w * 2, 0.f);
            pfor(w, [&](int x) {
                if (x < 4 || x >= w - 4) return;
                std::vector<float> d;
                d.reserve(h / 2 + 1);
                for (int py = 0; py < 2; py++) {
                    d.clear();
                    for (int y = py; y < h; y += 2) {
                        const float* c = &m[(size_t)y * w + x];
                        d.push_back(c[0] - 0.25f * (c[-2] + c[2] + c[-4] + c[4]));
                    }
                    offC[(size_t)x * 2 + py] = std::clamp(median(d), -lim, lim);
                }
            });
            pfor(h, [&](int y) {
                for (int x = 0; x < w; x++) m[(size_t)y * w + x] -= offC[(size_t)x * 2 + (y & 1)];
            });
            if (pass == 0) {
                for (float v : off) bandRow += std::fabs(v);
                for (float v : offC) bandCol += std::fabs(v);
                bandRow /= std::max(lim, 1e-9f) * off.size();
                bandCol /= std::max(lim, 1e-9f) * offC.size();
            }
        }
    }
    LOGI("native banding row=%.2f col=%.2f (mean offset / limit)", bandRow, bandCol);
    auto tMerge = ms(t0);

    // Shading + white balance + highlight clip on the mosaic.
    const float gMin = std::min({gains[0], gains[1], gains[2], gains[3]});
    auto kind = [&](int x, int y) {
        bool rRow = (y & 1) == ry, rCol = (x & 1) == rx;
        return rRow ? (rCol ? 0 : 1) : (rCol ? 2 : 3);
    };
    pfor(h, [&](int y) {
        float fy = y * (sRows - 1.f) / (h - 1);
        int y0 = std::min((int)fy, sRows - 1), y1 = std::min(y0 + 1, sRows - 1);
        float wy = fy - y0;
        for (int x = 0; x < w; x++) {
            int k = kind(x, y);
            float fx = x * (sCols - 1.f) / (w - 1);
            int x0 = std::min((int)fx, sCols - 1), x1 = std::min(x0 + 1, sCols - 1);
            float wx = fx - x0;
            const float* s = &shade[(size_t)k * sCols * sRows];
            float sg = (s[y0 * sCols + x0] * (1 - wx) + s[y0 * sCols + x1] * wx) * (1 - wy) +
                       (s[y1 * sCols + x0] * (1 - wx) + s[y1 * sCols + x1] * wx) * wy;
            float& v = m[(size_t)y * w + x];
            v = std::min(std::clamp(v, 0.f, 1.f) * gains[k], gMin) * sg;
        }
    });

    // Malvar-He-Cutler demosaic + colour matrix -> linear sRGB (scene-referred, still at capture exposure).
    Plane R(w, h), G(w, h), B(w, h), Y(w, h);
    auto at = [&](int x, int y) {
        x = x < 0 ? x + 2 : (x >= w ? x - 2 : x);
        y = y < 0 ? y + 2 : (y >= h ? y - 2 : y);
        return m[(size_t)y * w + x];
    };
    pfor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            float c = at(x, y), n = at(x, y - 1), s = at(x, y + 1), we = at(x - 1, y), ea = at(x + 1, y);
            float nn = at(x, y - 2), ss = at(x, y + 2), ww = at(x - 2, y), ee = at(x + 2, y);
            float diag = at(x - 1, y - 1) + at(x + 1, y - 1) + at(x - 1, y + 1) + at(x + 1, y + 1);
            float cross2 = nn + ss + ww + ee, cross1 = n + s + we + ea;
            float r, g, b;
            switch (kind(x, y)) {
                case 0:
                    r = c;
                    g = (4 * c + 2 * cross1 - cross2) / 8;
                    b = (6 * c + 2 * diag - 1.5f * cross2) / 8;
                    break;
                case 3:
                    b = c;
                    g = (4 * c + 2 * cross1 - cross2) / 8;
                    r = (6 * c + 2 * diag - 1.5f * cross2) / 8;
                    break;
                case 1:
                    g = c;
                    r = (5 * c + 4 * (we + ea) - (ww + ee) - diag + 0.5f * (nn + ss)) / 8;
                    b = (5 * c + 4 * (n + s) - (nn + ss) - diag + 0.5f * (ww + ee)) / 8;
                    break;
                default:
                    g = c;
                    b = (5 * c + 4 * (we + ea) - (ww + ee) - diag + 0.5f * (nn + ss)) / 8;
                    r = (5 * c + 4 * (n + s) - (nn + ss) - diag + 0.5f * (ww + ee)) / 8;
            }
            r = std::max(r, 0.f);
            g = std::max(g, 0.f);
            b = std::max(b, 0.f);
            float lr = std::max(ccm[0] * r + ccm[1] * g + ccm[2] * b, 0.f);
            float lg = std::max(ccm[3] * r + ccm[4] * g + ccm[5] * b, 0.f);
            float lb = std::max(ccm[6] * r + ccm[7] * g + ccm[8] * b, 0.f);
            R.at(x, y) = lr;
            G.at(x, y) = lg;
            B.at(x, y) = lb;
            Y.at(x, y) = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb;
        }
    });
    std::vector<float>().swap(m);
    auto tDemosaic = ms(t0);

    // Noise level function of every pyramid band, measured on this photo's linear luma.
    constexpr int NR_LEVELS = 5;
    std::vector<Nlf> nlf;
    {
        Plane cur;
        const Plane* c = &Y;
        for (int l = 0; l < NR_LEVELS; l++) {
            Plane g = half(*c);
            Plane up = upTo(g, c->w, c->h);
            Plane lap(c->w, c->h);
            for (size_t i = 0; i < lap.d.size(); i++) lap.d[i] = c->d[i] - up.d[i];
            Nlf n = fitNlf(lap, up, l == 0 ? 3 : (l == 1 ? 2 : 1));
            nlf.push_back(n);
            LOGI("native nlf band=%d a=%.3g b=%.3g sigma@0.01=%.5f sigma@0.1=%.5f", l, n.a, n.b, n.sigma(0.01f),
                 n.sigma(0.1f));
            cur = std::move(g);
            c = &cur;
        }
    }

    // HDR+ dynamic range compression: fuse the captured (short) exposure with a brighter synthetic
    // one, so highlights come from the short frame and shadows from the long one.
    // Tone curve is low-frequency: fuse at half resolution, then apply the per-pixel luma gain at full
    // resolution so fine detail stays untouched.
    const float longGain = exposure * 1.4f;
    Plane Yh = half(Y);
    std::vector<Plane> ex, wt;
    for (float gk : {1.f, exposure, longGain}) {
        Plane e(Yh.w, Yh.h), q(Yh.w, Yh.h);
        pfor(Yh.h, [&](int y) {
            for (int x = 0; x < Yh.w; x++) {
                float v = encLut()(Yh.at(x, y) * gk);
                e.at(x, y) = v;
                q.at(x, y) = wLut()(v);
            }
        });
        ex.push_back(std::move(e));
        wt.push_back(std::move(q));
    }
    int levels = std::max(1, (int)std::log2((float)std::min(Yh.w, Yh.h)) - 3);
    Plane Fh = fuse(ex, wt, levels);
    pfor(Yh.h, [&](int y) {
        for (int x = 0; x < Yh.w; x++) Fh.at(x, y) = decLut()(Fh.at(x, y)) / std::max(Yh.at(x, y), 1e-5f);
    });
    Plane gainUp = upTo(Fh, w, h);
    Fh = Plane();
    Yh = Plane();
    // Scene luma with part of the fusion's local compression (AgX rolls the highlights off itself).
    const float beta = 0.6f;
    Plane S(w, h);
    pfor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            float gl = std::max(gainUp.at(x, y), 1e-6f) / exposure;
            S.at(x, y) = Y.at(x, y) * exposure * std::exp(beta * std::log(gl));
        }
    });
    gainUp = Plane();
    auto tFuse = ms(t0);

    // Exposure key from how bright the scene really is (EV100 from the lens f-number, shutter, ISO
    // and the merged level): daylight gets the photographic 18 % grey, dim scenes slightly less (0.16), so a night
    // photo stays a little darker than day, as Night Sight renders it, only cleaner and brighter.
    std::vector<int> lh(1024, 0);
    size_t lcount = 0;
    for (size_t k = 0; k < S.d.size(); k += 7, lcount++)
        lh[std::clamp((int)((std::log2(std::max(S.d[k], 1e-9f)) + 20.f) * 32.f), 0, 1023)]++;
    auto lpct = [&](double q) {
        size_t c = 0;
        int i = 0;
        for (; i < 1023; i++) {
            c += lh[i];
            if (c > lcount * q) break;
        }
        return std::exp2(i / 32.f - 20.f);
    };
    const float medS = std::max(lpct(0.5), 1e-6f);
    float ymed;
    {
        std::vector<float> yv;
        yv.reserve(Y.d.size() / 31 + 1);
        for (size_t k = 0; k < Y.d.size(); k += 31) yv.push_back(Y.d[k]);
        std::nth_element(yv.begin(), yv.begin() + yv.size() / 2, yv.end());
        ymed = std::max(yv[yv.size() / 2], 1e-6f);
    }
    const float evScene = ev100 + std::log2(ymed / 0.18f);
    const float tk = std::clamp((evScene + 3.f) / 8.f, 0.f, 1.f);
    const float key = std::exp(std::log(0.16f) + (std::log(0.18f) - std::log(0.16f)) * tk);
    const float Kx = std::clamp(key / medS, 0.05f, 64.f);
    // Flare / veiling glare: half of the darkest 0.3 % is lifted haze, not scene.
    const float black = 0.5f * lpct(0.003) * Kx;
    pfor(h, [&](int y) {
        for (int x = 0; x < w; x++) S.at(x, y) = std::max(S.at(x, y) * Kx - black, 0.f);
    });

    // Luma in the AgX display domain: denoised and sharpened there, where the eye judges it.
    Plane F(w, h), jac(w, h);
    pfor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            float sv = S.at(x, y), yl = std::max(Y.at(x, y), 1e-6f);
            F.at(x, y) = agxCurve(sv);
            float sc = std::max(sv, std::exp2(AGX_MIN_EV));
            float dD = agxPolyD(agxNorm(sc)) / (AGX_RANGE * 0.69314718f * sc);
            jac.at(x, y) = std::min(dD * (sv + black) / yl, 400.f);
        }
    });
    {
        const float k2[4] = {2.2f, 2.0f, 1.8f, 1.6f};
        F = denoiseBands(std::move(F), Y, jac, nlf, 0, k2, 0.12f);
    }
    // Luma noise level from the median absolute high-pass (robust to edges), after the denoise (logged).
    float sigma;
    {
        Plane b0 = blur(F);
        std::vector<int> nh(4096, 0);
        size_t cnt = 0;
        for (size_t k = 0; k < F.d.size(); k += 5, cnt++)
            nh[std::min(4095, (int)(std::fabs(F.d[k] - b0.d[k]) * 16384.f))]++;
        size_t c = 0;
        int i = 0;
        for (; i < 4095; i++) {
            c += nh[i];
            if (c > cnt / 2) break;
        }
        sigma = std::max(1.4826f * (i / 16384.f) / 0.85f, 1e-3f);
    }
    // Sharpening sized to the lens: the diffraction spot (f-number vs pixel pitch) sets how much detail
    // the optics already softened. Whatever is still within the local noise is cored out, never sharpened.
    const float sharpAmt = std::clamp(0.45f + 0.4f * blurPx, 0.5f, 1.2f);
    Plane Fb = blurPx > 1.3f ? blur(blur(F)) : blur(F);
    Plane Fl = half(half(F));
    Fl = blur(blur(blur(Fl)));
    Fl = upTo(upTo(Fl, (w + 1) / 2, (h + 1) / 2), w, h);
    static const AgxInverse agxInv;
    pfor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            float f = F.at(x, y);
            float d = f - Fb.at(x, y);
            float core = 1.2f * jac.at(x, y) * nlf[0].sigma(Y.at(x, y));
            d = std::copysign(std::max(std::fabs(d) - core, 0.f), d);
            float v = std::clamp(f + sharpAmt * d + 0.2f * (f - Fl.at(x, y)), 0.f, 1.f);
            F.at(x, y) = agxInv(v);
        }
    });
    Fb = Plane();
    Fl = Plane();
    jac = Plane();
    LOGI("native tone ev100=%.2f evScene=%.2f key=%.3f K=%.3f black=%.5f sharp=%.2f (blurPx %.2f) lumaSigma=%.4f",
         ev100, evScene, key, Kx, black, sharpAmt, blurPx, sigma);

    // Colour: scene-linear RGB scaled with its luma, then AgX per channel (natural hue and roll-off),
    // a touch of saturation (AgX's base look is muted); gain map from scene vs SDR luminance.
    // AgX's base look is flat: a contrast power on the display values (Blender's "Punchy" look) plus
    // saturation. Key, power and saturation chosen on dumped RAW bursts with the host harness.
    const float satK = 1.4f - 0.1f * tk;
    const float lookPow = 1.2f;
    const float lnMax = std::log(rmax);
    jint* pixels = env->GetIntArrayElements(jpixels, nullptr);
    jbyte* gm = env->GetByteArrayElements(jgm, nullptr);
    const int gmW = (w + gmStep - 1) / gmStep, gmH = (h + gmStep - 1) / gmStep;
    std::vector<float> gmAcc((size_t)gmW * gmH, 0.f);
    std::vector<int> gmN((size_t)gmW * gmH, 0);
    pfor(gmH, [&](int by) {
        for (int y = by * gmStep; y < std::min(h, (by + 1) * gmStep); y++) {
            for (int x = 0; x < w; x++) {
                float yl = std::max(Y.at(x, y), 1e-6f);
                float scene = F.at(x, y);
                float ratio = scene / yl;
                float r = R.at(x, y) * ratio, g = G.at(x, y) * ratio, b = B.at(x, y) * ratio;
                agxRgb(r, g, b);
                r = std::pow(std::max(r, 0.f), lookPow);
                g = std::pow(std::max(g, 0.f), lookPow);
                b = std::pow(std::max(b, 0.f), lookPow);
                float yy = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                r = yy + (r - yy) * satK;
                g = yy + (g - yy) * satK;
                b = yy + (b - yy) * satK;
                r = std::clamp(r, 0.f, 1.f);
                g = std::clamp(g, 0.f, 1.f);
                b = std::clamp(b, 0.f, 1.f);
                R.at(x, y) = r;
                G.at(x, y) = g;
                B.at(x, y) = b;
                float ysdr = 0.2126f * decLut()(r) + 0.7152f * decLut()(g) + 0.0722f * decLut()(b);
                float t = std::clamp((scene - 0.15f) / 1.35f, 0.f, 1.f);
                t = t * t * (3.f - 2.f * t);
                float expand = 1.f + (rmax - 1.f) * t * (0.8f + 0.2f * t);
                float restore = (scene + 1.f / 64) / (ysdr + 1.f / 64);
                float gain = std::clamp(std::max(expand, restore * t + (1.f - t)), 1.f, rmax);
                size_t gi = (size_t)by * gmW + x / gmStep;
                gmAcc[gi] += gain;
                gmN[gi]++;
            }
        }
    });
    S = Plane();
    F = Plane();
    {
        Plane Yd(w, h), Cb(w, h), Cr(w, h);
        pfor(h, [&](int y) {
            for (int x = 0; x < w; x++) {
                float r = R.at(x, y), g = G.at(x, y), b = B.at(x, y);
                float yy = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                Yd.at(x, y) = yy;
                Cb.at(x, y) = b - yy;
                Cr.at(x, y) = r - yy;
            }
        });
        Plane yq = half(Yd), cbq = half(Cb), crq = half(Cr);
        Cb = Plane();
        Cr = Plane();
        float sY = std::max(0.05f, 4.f * sigma);
        // Very dim scenes (front camera indoors at ISO 3000+) leave coarse colour speckle: scale the
        // chroma range with the measured luma noise and add a third pass there.
        // Colour noise measured on the chroma itself (median of the high-pass, robust to edges).
        float cSig;
        {
            Plane bb = blur(cbq), br = blur(crq);
            std::vector<int> nh(4096, 0);
            size_t cnt = 0;
            for (size_t k = 0; k < cbq.d.size(); k += 3, cnt += 2) {
                nh[std::min(4095, (int)(std::fabs(cbq.d[k] - bb.d[k]) * 16384.f))]++;
                nh[std::min(4095, (int)(std::fabs(crq.d[k] - br.d[k]) * 16384.f))]++;
            }
            size_t c = 0;
            int i = 0;
            for (; i < 4095; i++) {
                c += nh[i];
                if (c > cnt / 2) break;
            }
            cSig = 1.4826f * (i / 16384.f) / 0.85f;
        }
        float sC = std::clamp(2.5f * cSig, 0.05f, 0.25f);
        int passes = cSig > 0.02f ? 3 : 2;
        for (int it = 0; it < passes; it++) chromaDenoise(yq, cbq, crq, sY, sC);
        LOGI("native chroma sigma=%.4f range=%.3f passes=%d", cSig, sC, passes);
        Plane cbU = upTo(cbq, w, h), crU = upTo(crq, w, h);
        pfor(h, [&](int y) {
            for (int x = 0; x < w; x++) {
                float yy = Yd.at(x, y);
                float r = std::clamp(yy + crU.at(x, y), 0.f, 1.f), b = std::clamp(yy + cbU.at(x, y), 0.f, 1.f);
                float g = std::clamp((yy - 0.2126f * r - 0.0722f * b) / 0.7152f, 0.f, 1.f);
                pixels[(size_t)y * w + x] = (int)(0xFF000000u | ((uint32_t)(r * 255.f + 0.5f) << 16) |
                                                  ((uint32_t)(g * 255.f + 0.5f) << 8) | (uint32_t)(b * 255.f + 0.5f));
            }
        });
    }
    LOGI("native nr+color done at %ld ms", ms(t0));
    int boosted = 0;
    for (size_t i = 0; i < gmAcc.size(); i++) {
        float v = gmN[i] ? std::log(gmAcc[i] / gmN[i]) / lnMax : 0.f;
        gm[i] = (jbyte)std::clamp((int)(v * 255.f + 0.5f), 0, 255);
        if (gm[i] != 0) boosted++;
    }
    env->ReleaseIntArrayElements(jpixels, pixels, 0);
    env->ReleaseByteArrayElements(jgm, gm, 0);
    auto tEnd = ms(t0);

    char buf[256];
    snprintf(buf, sizeof buf,
             "gray=%ld align=%ld merge=%ld demosaic=%ld fuse=%ld finish=%ld ms, black=%.3f boosted=%.1f%%", tGray,
             tAlign - tGray, tMerge - tAlign, tDemosaic - tMerge, tFuse - tDemosaic, tEnd - tFuse, black,
             boosted * 100.f / gmAcc.size());
    LOGI("native %s", buf);
    return env->NewStringUTF(buf);
}

extern "C" JNIEXPORT jlong JNICALL Java_app_gpcam_NativePipeline_copyRaw(JNIEnv* env, jobject, jobject buf,
                                                                         jint rowStride, jint w, jint h) {
    auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buf));
    if (!src) return 0;
    auto* dst = new uint16_t[(size_t)w * h];
    for (int y = 0; y < h; y++) memcpy(dst + (size_t)y * w, src + (size_t)y * rowStride, (size_t)w * 2);
    return reinterpret_cast<jlong>(dst);
}

// Black level per CFA position from a long and a short frame at the same ISO (short = ratio x long
// in exposure): per 32x32 px block b = (mS - r*mL) / (1 - r); median over the darker 70 % of the
// unclipped blocks (least motion and clipping error). Returns [b0, b1, b2, b3, blocks used].
extern "C" JNIEXPORT jfloatArray JNICALL Java_app_gpcam_NativePipeline_estimateBlack(JNIEnv* env, jobject, jlong lh,
                                                                                     jlong sh, jint w, jint h, jfloat r,
                                                                                     jfloat white) {
    const uint16_t* L = reinterpret_cast<const uint16_t*>(lh);
    const uint16_t* S = reinterpret_cast<const uint16_t*>(sh);
    const int K = 16, bw = (w / 2) / K, bh = (h / 2) / K;
    float out[5] = {0, 0, 0, 0, 0};
    int used = 1 << 30;
    for (int p = 0; p < 4; p++) {
        const int py = p >> 1, px = p & 1;
        std::vector<float> ml((size_t)bw * bh, -1.f), est((size_t)bw * bh, 0.f);
        pfor(bh, [&](int by) {
            for (int bx = 0; bx < bw; bx++) {
                double sl = 0, ss = 0;
                for (int j = 0; j < K; j++) {
                    size_t row = (size_t)((by * K + j) * 2 + py) * w;
                    for (int i = 0; i < K; i++) {
                        size_t idx = row + (size_t)(bx * K + i) * 2 + px;
                        sl += L[idx];
                        ss += S[idx];
                    }
                }
                float mL = sl / (K * K), mS = ss / (K * K);
                if (mL > 0.7f * white) continue;
                ml[(size_t)by * bw + bx] = mL;
                est[(size_t)by * bw + bx] = (mS - r * mL) / (1.f - r);
            }
        });
        std::vector<float> lv;
        for (float v : ml)
            if (v >= 0.f) lv.push_back(v);
        if (lv.size() < 100) return nullptr;
        std::nth_element(lv.begin(), lv.begin() + lv.size() * 7 / 10, lv.end());
        const float thr = lv[lv.size() * 7 / 10];
        std::vector<float> e;
        for (size_t i = 0; i < ml.size(); i++)
            if (ml[i] >= 0.f && ml[i] <= thr) e.push_back(est[i]);
        std::nth_element(e.begin(), e.begin() + e.size() / 2, e.end());
        out[p] = e[e.size() / 2];
        used = std::min(used, (int)e.size());
    }
    out[4] = (float)used;
    jfloatArray res = env->NewFloatArray(5);
    env->SetFloatArrayRegion(res, 0, 5, out);
    return res;
}

extern "C" JNIEXPORT jobject JNICALL Java_app_gpcam_NativePipeline_rawBuffer(JNIEnv* env, jobject, jlong handle, jint w,
                                                                             jint h) {
    return env->NewDirectByteBuffer(reinterpret_cast<void*>(handle), (jlong)w * h * 2);
}

// ---- Night from the ISP's own frames (YUV_420_888): the phone's ISP does black level, colour,
// white balance, shading and its tuned processing; the app only aligns and merges the burst. ----

// Copies one YUV_420_888 image into native memory: Y (w x h) then interleaved U,V (w/2 x h/2).
// Allocated as uint16_t so freeRaw() releases it like a RAW frame.
extern "C" JNIEXPORT jlong JNICALL Java_app_gpcam_NativePipeline_copyYuv(JNIEnv* env, jobject, jobject jy, jint yRow,
                                                                         jobject ju, jobject jv, jint uvRow, jint uvPix,
                                                                         jint w, jint h) {
    auto* py = static_cast<const uint8_t*>(env->GetDirectBufferAddress(jy));
    auto* pu = static_cast<const uint8_t*>(env->GetDirectBufferAddress(ju));
    auto* pv = static_cast<const uint8_t*>(env->GetDirectBufferAddress(jv));
    if (!py || !pu || !pv) return 0;
    const int cw = w / 2, ch = h / 2;
    const size_t n = (size_t)w * h + (size_t)cw * ch * 2;
    auto* d16 = new uint16_t[(n + 1) / 2];
    auto* d = reinterpret_cast<uint8_t*>(d16);
    for (int r = 0; r < h; r++) memcpy(d + (size_t)r * w, py + (size_t)r * yRow, w);
    uint8_t* uv = d + (size_t)w * h;
    for (int r = 0; r < ch; r++) {
        const uint8_t* ur = pu + (size_t)r * uvRow;
        const uint8_t* vr = pv + (size_t)r * uvRow;
        uint8_t* o = uv + (size_t)r * cw * 2;
        for (int c = 0; c < cw; c++) {
            o[c * 2] = ur[(size_t)c * uvPix];
            o[c * 2 + 1] = vr[(size_t)c * uvPix];
        }
    }
    return reinterpret_cast<jlong>(d16);
}

// Full-resolution refinement of a half-resolution tile grid, to a fraction of a pixel: the half-res
// search moves frames in steps of 2 pixels, so up to 1 pixel of misalignment was left and averaging
// it blurred fine detail (2026-12-15 Pixel 10 Pro Photo: detail 9.5 single shot -> 7.1 merged). Each
// tile tries the 3x3 whole-pixel neighbours of its offset (sum of squared differences, every other
// row) and a parabola through the costs gives the sub-pixel part (HDR+, Hasinoff et al. 2016, 4.3).
static void refineFull(const uint8_t* yr, const uint8_t* ya, int w, int h, const Grid& g, std::vector<float>& fo) {
    fo.assign(g.off.size(), 0.f);
    pfor(g.ny, [&](int ty) {
        for (int tx = 0; tx < g.nx; tx++) {
            const int t = ty * g.nx + tx;
            const int bx = 2 * g.off[t * 2], by = 2 * g.off[t * 2 + 1];
            fo[t * 2] = (float)bx;
            fo[t * 2 + 1] = (float)by;
            const int x0 = 2 * (g.origin + tx * g.step), y0 = 2 * (g.origin + ty * g.step), S = 2 * g.size;
            const int xs = std::max(std::max(x0, 0), 1 - bx), xe = std::min(std::min(x0 + S, w), w - bx - 1);
            const int ys = std::max(std::max(y0, 0), 1 - by), ye = std::min(std::min(y0 + S, h), h - by - 1);
            if (xe - xs < S / 2 || ye - ys < S / 2) continue;
            float c[3][3];
            for (int j = -1; j <= 1; j++)
                for (int i = -1; i <= 1; i++) {
                    float sum = 0.f;
                    for (int y = ys; y < ye; y += 2) {
                        const uint8_t* pr = yr + (size_t)y * w;
                        const uint8_t* pa = ya + (size_t)(y + by + j) * w + bx + i;
                        for (int x = xs; x < xe; x += 2) {
                            const float d = (float)pr[x] - (float)pa[x];
                            sum += d * d;
                        }
                    }
                    c[j + 1][i + 1] = sum;
                }
            int bi = 0, bj = 0;
            for (int j = -1; j <= 1; j++)
                for (int i = -1; i <= 1; i++)
                    if (c[j + 1][i + 1] < c[bj + 1][bi + 1]) {
                        bi = i;
                        bj = j;
                    }
            float sx = 0.f, sy = 0.f;
            if (bi == 0) {
                const float den = c[bj + 1][0] - 2.f * c[bj + 1][1] + c[bj + 1][2];
                if (den > 1e-3f) sx = std::clamp(0.5f * (c[bj + 1][0] - c[bj + 1][2]) / den, -0.5f, 0.5f);
            }
            if (bj == 0) {
                const float den = c[0][bi + 1] - 2.f * c[1][bi + 1] + c[2][bi + 1];
                if (den > 1e-3f) sy = std::clamp(0.5f * (c[0][bi + 1] - c[2][bi + 1]) / den, -0.5f, 0.5f);
            }
            fo[t * 2] = bx + bi + sx;
            fo[t * 2 + 1] = by + bj + sy;
        }
    });
}

// Catmull-Rom weights for a sample at fraction t past the second of four taps (sharp, no blur at t=0).
static inline void cubicW(float t, float* k) {
    const float t2 = t * t, t3 = t2 * t;
    k[0] = -0.5f * t3 + t2 - 0.5f * t;
    k[1] = 1.5f * t3 - 2.5f * t2 + 1.f;
    k[2] = -1.5f * t3 + 2.f * t2 + 0.5f * t;
    k[3] = 0.5f * t3 - 0.5f * t2;
}

// Luma of an 8-bit plane at a fractional position, bicubic (Catmull-Rom), edges clamped.
static inline float sampleCubic(const uint8_t* p, int w, int h, float sx, float sy) {
    const int ix = (int)std::floor(sx), iy = (int)std::floor(sy);
    float kx[4], ky[4];
    cubicW(sx - ix, kx);
    cubicW(sy - iy, ky);
    float v = 0.f;
    for (int j = 0; j < 4; j++) {
        const uint8_t* row = p + (size_t)std::clamp(iy - 1 + j, 0, h - 1) * w;
        float r = 0.f;
        for (int i = 0; i < 4; i++) r += kx[i] * row[std::clamp(ix - 1 + i, 0, w - 1)];
        v += ky[j] * r;
    }
    return v;
}

// Aligns every frame to the reference (same coarse-to-fine tile search as the RAW merge, on the
// half-resolution luma) and merges pixel by pixel: offsets and tile weights are interpolated
// between tile centres, and each pixel's weight falls off with its difference to the reference
// (Wiener-style, so moving or misaligned parts keep the reference). Chroma follows the luma weights.
std::string mergeYuvCore(const std::vector<jlong>& hs, int w, int h, int ref, float gain, const float* cm, jint* px) {
    auto t0 = Clock::now();
    const int nf = (int)hs.size();
    auto Yp = [&](int f) { return reinterpret_cast<const uint8_t*>(hs[f]); };
    auto UVp = [&](int f) { return reinterpret_cast<const uint8_t*>(hs[f]) + (size_t)w * h; };
    const int gw = w / 2, gh = h / 2, cw = w / 2, ch = h / 2;
    auto gray = [&](int f) {
        Plane g(gw, gh);
        const uint8_t* yp = Yp(f);
        pfor(gh, [&](int r) {
            const uint8_t* a = yp + (size_t)(2 * r) * w;
            const uint8_t* b = a + w;
            for (int x = 0; x < gw; x++) g.at(x, r) = 0.25f * (a[2 * x] + a[2 * x + 1] + b[2 * x] + b[2 * x + 1]);
        });
        return g;
    };
    Plane r0 = gray(ref), r1 = down(r0, 4), r2 = down(r1, 4);
    // Noise of one frame (full-res luma, 8-bit units) from the robust high-pass of the half-res gray.
    float sigma;
    {
        Plane b = blur(r0);
        std::vector<float> d;
        d.reserve(r0.d.size() / 7 + 1);
        for (size_t k = 0; k < r0.d.size(); k += 7) d.push_back(std::fabs(r0.d[k] - b.d[k]));
        std::nth_element(d.begin(), d.begin() + d.size() / 2, d.end());
        sigma = std::clamp(1.4826f * d[d.size() / 2] * 2.f, 0.5f, 40.f);
    }
    const int TS = 16, ST = 8;
    // Align every frame first: the frame-to-frame differences tell the real noise. The ISP denoises
    // each frame on its own, so the noise measured inside one frame is far below the difference between
    // two frames (2026-12-15 Poco: in-frame sigma 0.62, frames rejected as "different", 1.6 of 5 kept).
    // Most tiles of a well-aligned frame show only noise, so the median tile cost gives it; it is held
    // within 1x-3x the in-frame value, so a frame that really moved can never pass as noise.
    std::vector<Grid> grids(nf);
    std::vector<std::vector<float>> fine(nf);
    std::vector<float> medCost;
    for (int f = 0; f < nf; f++) {
        if (f == ref) continue;
        Plane a0 = gray(f), a1 = down(a0, 4), a2 = down(a1, 4);
        Grid g2 = alignLevel(r2, a2, 8, 8, 0, 4, [](int, int, int& x, int& y) { x = y = 0; });
        Grid g1 = alignLevel(r1, a1, 8, 8, 0, 4,
                             [&](int cx, int cy, int& x, int& y) { lookup(g2, cx / 4, cy / 4, 4, x, y); });
        grids[f] = alignLevel(r0, a0, TS, ST, -ST, 2,
                              [&](int cx, int cy, int& x, int& y) { lookup(g1, cx / 4, cy / 4, 4, x, y); });
        refineFull(Yp(ref), Yp(f), w, h, grids[f], fine[f]);
        std::vector<float> cs;
        for (float v : grids[f].cost)
            if (v < 1e29f) cs.push_back(v);
        if (!cs.empty()) {
            std::nth_element(cs.begin(), cs.begin() + cs.size() / 2, cs.end());
            medCost.push_back(cs[cs.size() / 2]);
        }
    }
    const float sigmaIn = sigma;
    const auto tAlign = ms(t0);
    if (!medCost.empty()) {
        std::nth_element(medCost.begin(), medCost.begin() + medCost.size() / 2, medCost.end());
        const float sigmaT = medCost[medCost.size() / 2] / (1.128f * 1.4142f * 0.5f);
        sigma = std::clamp(sigmaT, sigmaIn, 3.f * sigmaIn);
    }
    const float c = 4.f, sig2 = 2.f * sigma * sigma;
    const float nExp = 1.128f * 1.4142f * sigma * 0.5f;
    std::vector<float> numY((size_t)w * h, 0.f), denY((size_t)w * h, 0.f);
    std::vector<float> numU((size_t)cw * ch, 0.f), numV((size_t)cw * ch, 0.f), denC((size_t)cw * ch, 0.f);
    char sbuf[64];
    std::string tws;
    for (int f = 0; f < nf; f++) {
        if (f == ref) continue;
        const Grid& g = grids[f];
        std::vector<float> tw((size_t)g.nx * g.ny);
        double twm = 0;
        for (size_t t = 0; t < tw.size(); t++) {
            tw[t] = std::clamp(1.f - (g.cost[t] - 1.5f * nExp) / (3.f * nExp), 0.f, 1.f);
            twm += tw[t];
        }
        snprintf(sbuf, sizeof sbuf, "%s%.2f", tws.empty() ? "" : ",", twm / tw.size());
        tws += sbuf;
        const float c0 = g.origin + TS / 2.f;
        const std::vector<float>& fo = fine[f];
        const uint8_t* ya = Yp(f);
        const uint8_t* uva = UVp(f);
        const uint8_t* yr0 = Yp(ref);
        pfor(h, [&](int y) {
            float fy = std::clamp((y * 0.5f - c0) / ST, 0.f, g.ny - 1.001f);
            int ty = (int)fy;
            float wy = fy - ty;
            const uint8_t* yr = yr0 + (size_t)y * w;
            for (int x = 0; x < w; x++) {
                float fx = std::clamp((x * 0.5f - c0) / ST, 0.f, g.nx - 1.001f);
                int tx = (int)fx;
                float wx = fx - tx;
                int t00 = ty * g.nx + tx, t01 = t00 + 1, t10 = t00 + g.nx, t11 = t10 + 1;
                float k00 = (1 - wx) * (1 - wy), k01 = wx * (1 - wy), k10 = (1 - wx) * wy, k11 = wx * wy;
                float wt = k00 * tw[t00] + k01 * tw[t01] + k10 * tw[t10] + k11 * tw[t11];
                if (wt <= 0.01f) continue;
                const float ox = k00 * fo[t00 * 2] + k01 * fo[t01 * 2] + k10 * fo[t10 * 2] + k11 * fo[t11 * 2];
                const float oy =
                    k00 * fo[t00 * 2 + 1] + k01 * fo[t01 * 2 + 1] + k10 * fo[t10 * 2 + 1] + k11 * fo[t11 * 2 + 1];
                const float sx = x + ox, sy = y + oy;
                if (sx < 0.f || sx > w - 1.f || sy < 0.f || sy > h - 1.f) continue;
                float vr = yr[x], va = sampleCubic(ya, w, h, sx, sy);
                float d = va - vr;
                float wp = wt * c * sig2 / (c * sig2 + d * d);
                size_t i = (size_t)y * w + x;
                numY[i] += wp * va;
                denY[i] += wp;
                if (((x | y) & 1) == 0) {
                    size_t ci = (size_t)(y >> 1) * cw + (x >> 1);
                    // chroma sample k covers luma 2k..2k+1: its centre is at luma 2k+0.5
                    const float cxf = std::clamp((sx - 0.5f) * 0.5f, 0.f, cw - 1.001f);
                    const float cyf = std::clamp((sy - 0.5f) * 0.5f, 0.f, ch - 1.001f);
                    const int qx = (int)cxf, qy = (int)cyf;
                    const float fx2 = cxf - qx, fy2 = cyf - qy;
                    const uint8_t* q0 = uva + ((size_t)qy * cw + qx) * 2;
                    const uint8_t* q1 = q0 + (size_t)cw * 2;
                    const float b00 = (1 - fx2) * (1 - fy2), b01 = fx2 * (1 - fy2), b10 = (1 - fx2) * fy2,
                                b11 = fx2 * fy2;
                    numU[ci] += wp * (b00 * q0[0] + b01 * q0[2] + b10 * q1[0] + b11 * q1[2]);
                    numV[ci] += wp * (b00 * q0[1] + b01 * q0[3] + b10 * q1[1] + b11 * q1[3]);
                    denC[ci] += wp;
                }
            }
        });
    }
    auto tMerge = ms(t0);
    const uint8_t* yr = Yp(ref);
    const uint8_t* uvr = UVp(ref);
    Plane Y(w, h);
    pfor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            size_t i = (size_t)y * w + x;
            Y.at(x, y) = (yr[i] + numY[i]) / (1.f + denY[i]);
        }
    });
    std::vector<float> eff;
    for (size_t k = 0; k < denY.size(); k += 997) eff.push_back(1.f + denY[k]);
    std::nth_element(eff.begin(), eff.begin() + eff.size() / 2, eff.end());
    const float effMed = eff[eff.size() / 2];
    std::vector<float>().swap(numY);
    // Spatially varying strength (Liba et al. 2019, 3.3): where the merge took less from the other frames
    // (motion, misalignment) the picture keeps more noise, by effMed / (frames merged there); the
    // measured noise level is scaled by that, so those places get more smoothing and the rest no more.
    Plane S(w, h);
    S.d.swap(denY);
    for (float& v : S.d) v = std::clamp(effMed / (1.f + v), 0.5f, (float)nf);
    Plane Sc = half(S);
    if (Sc.w != cw || Sc.h != ch) Sc = Plane();
    // Noise the merge could not remove (too few frames for the light, a small sensor): measured on the
    // merged picture itself and smoothed only where it is flat, edge-preserving, with a strength set by
    // that measurement, so a clean merge (big sensor, good light) is left as it is. Chroma noise (colour
    // blotches) gets a wider window: colour carries little fine detail.
    Plane Uc(cw, ch), Vc(cw, ch);
    pfor(ch, [&](int y) {
        for (int x = 0; x < cw; x++) {
            const size_t ci = (size_t)y * cw + x;
            Uc.d[ci] = (uvr[ci * 2] + numU[ci]) / (1.f + denC[ci]) - 128.f;
            Vc.d[ci] = (uvr[ci * 2 + 1] + numV[ci]) / (1.f + denC[ci]) - 128.f;
        }
    });
    std::vector<float>().swap(numU);
    std::vector<float>().swap(numV);
    std::vector<float>().swap(denC);
    const auto tPre = ms(t0);
    const float nLuma = noiseOf(Y);
    const auto bandsBefore = noiseByBand(Y);
    const auto tStat = ms(t0);
    // The tone curve and the colour gain after the denoise lift what noise is left (2026-12-15 Poco:
    // mid-tones +19, colour x1.21, the owner saw grain on a white cup). Denoise that much harder: the
    // lift is estimated here from the same statistics the tone curve uses (median, brightest 0.5 %).
    float amp = 1.f;
    {
        std::vector<int> hist(1024, 0);
        size_t n = 0;
        for (size_t k = 0; k < Y.d.size(); k += 13, n++) hist[std::clamp((int)(Y.d[k] * 4.f), 0, 1023)]++;
        size_t cum = 0;
        float m0 = 0.f, h0 = 0.f;
        for (int i = 0; i < 1024; i++) {
            cum += hist[i];
            if (m0 == 0.f && cum >= n / 2) m0 = std::max(i / 4.f, 1.f);
            if (cum >= n * 995 / 1000) {
                h0 = std::max(i / 4.f, 1.f);
                break;
            }
        }
        const float x = std::min(m0 * std::clamp(std::min(245.f / h0, 120.f / m0), 1.f, 3.f), 255.f);
        if (x < 120.f) amp = std::clamp(std::min(120.f, x + 30.f) / x, 1.f, 1.4f);
    }
    const float ampC = amp * (cm ? std::clamp(cm[12], 1.f, 1.4f) : 1.f);
    const auto nY2 = denoiseTwoScale(Y, 2, 1.5f * amp, true, &S);
    const auto tLuma = ms(t0);
    const Plane* sc = Sc.d.empty() ? nullptr : &Sc;
    const auto nU2 = denoiseTwoScale(Uc, 3, 2.f * ampC, false, sc);
    const auto nV2 = denoiseTwoScale(Vc, 3, 2.f * ampC, false, sc);
    Plane().d.swap(S.d);
    Plane().d.swap(Sc.d);
    const float nU = nU2.second, nV = nV2.second;
    const auto tChroma = ms(t0);
    const float nLumaAfter = noiseOf(Y);
    std::string bandLog;
    for (int b = 1; b < NOISE_BANDS; b += 3) {
        char t[24];
        snprintf(t, sizeof t, "%s%d:%.1f", b > 1 ? " " : "", b * 16, bandsBefore[b]);
        bandLog += t;
    }
    // Sharpening of the merged luma (the merge averages away the noise the ISP's own sharpening would
    // have amplified, so detail can be lifted further): unsharp mask, cored below twice the noise left
    // so the remaining grain is not lifted with it (soft threshold d^2/(d^2+t^2)).
    Plane B = blur(Y);
    const float SHARP = 0.7f;
    const float tCore = std::max(2.f * nLumaAfter, 0.6f), tCore2 = tCore * tCore;
    // Night brightening: frames shorter than the planned exposure (hand shake, ISO ceiling) are
    // lifted after the merge, where the noise is already down. Linear-light gain with a soft
    // shoulder over 0.7 so highlights roll off instead of clipping; chroma follows the luma ratio.
    const float gn = std::clamp(gain, 1.f, 4.f);
    Lut lift(4096, [&](float v) {
        float l = srgbDec(v) * gn;
        if (l > 0.7f) l = 0.7f + 0.3f * (1.f - std::exp(-(l - 0.7f) / 0.3f));
        return srgbEnc(l);
    });
    // Levels: some ISPs hand over night frames whose brightest parts stop far below white
    // (2026-12-15 Pixel 10 Pro: 99th percentile 142 of 255, whites came out grey, the photo dark).
    // Stretch so the brightest 0.5 % reach near white, but the mid-tone (median) no higher than 120, the
    // night brightness the capture aims at (owner's ratings 2026-12-15); only ever brightens, at most 3x.
    float lv = 1.f, ymed = 0.f, yhi = 0.f, y95 = 0.f, y02 = 0.f;
    {
        std::vector<int> hist(1024, 0);
        size_t n = 0;
        for (size_t k = 0; k < Y.d.size(); k += 13, n++) hist[std::clamp((int)(Y.d[k] * 4.f), 0, 1023)]++;
        size_t cum = 0;
        for (int i = 0; i < 1024; i++) {
            cum += hist[i];
            if (y02 == 0.f && cum >= n * 2 / 100) y02 = std::max(i / 4.f, 1.f);
            if (ymed == 0.f && cum >= n / 2) ymed = std::max(i / 4.f, 1.f);
            if (y95 == 0.f && cum >= n * 95 / 100) y95 = std::max(i / 4.f, 1.f);
            if (cum >= n * 995 / 1000) {
                yhi = std::max(i / 4.f, 1.f);
                break;
            }
        }
        lv = std::clamp(std::min(245.f / yhi, 120.f / ymed), 1.f, 3.f);
    }
    // Tone shape after the stretch, toward the owner's reference (LOSP Lens on the Pixel 10 Pro, 2026-12-15:
    // darkest 2 % at 13-16, median 125-142, 95th percentile 200-206). The Poco X3's ISP lifts its blacks
    // (30) and keeps its mid-tones low (median 94-108) while its bright parts already reach ~200: flat
    // and dark ("needs contrast", owner). A power curve lifted the blacks with the mids; a plain gain
    // blew the bright parts to 232. So a smooth monotone curve through the measured points: darkest
    // 2 % toward 16 (at most 40 % down), median toward 120 (at most +30), 95th percentile toward 195
    // (at most +30, never down), black and white fixed. A photo already there is left alone.
    std::vector<float> ax{0.f}, ay{0.f};
    auto anchor = [&](float x, float y) {
        if (x - ax.back() >= 6.f && x <= 249.f) {
            ax.push_back(x);
            ay.push_back(std::max(y, ay.back() + 1.f));
        }
    };
    const float x02 = std::min(y02 * lv, 255.f), xmd = std::min(ymed * lv, 255.f), x95 = std::min(y95 * lv, 255.f);
    const float t02 = x02 > 16.f ? std::max(16.f, 0.6f * x02) : x02;
    const float tmd = xmd < 120.f ? std::min(120.f, xmd + 30.f) : xmd;
    const float t95 = x95 < 195.f ? std::min(195.f, x95 + 30.f) : x95;
    anchor(x02, t02);
    anchor(xmd, tmd);
    anchor(x95, t95);
    ax.push_back(255.f);
    ay.push_back(255.f);
    const bool toneOn = std::fabs(t02 - x02) > 0.5f || std::fabs(tmd - xmd) > 0.5f || std::fabs(t95 - x95) > 0.5f;
    // monotone cubic (Fritsch-Carlson) through the anchors
    const size_t na = ax.size();
    std::vector<float> dk(na - 1), mk(na);
    for (size_t i = 0; i + 1 < na; i++) dk[i] = (ay[i + 1] - ay[i]) / (ax[i + 1] - ax[i]);
    mk[0] = dk[0];
    mk[na - 1] = dk[na - 2];
    for (size_t i = 1; i + 1 < na; i++) mk[i] = dk[i - 1] * dk[i] <= 0.f ? 0.f : 0.5f * (dk[i - 1] + dk[i]);
    for (size_t i = 0; i + 1 < na; i++) {
        const float al = mk[i] / dk[i], be = mk[i + 1] / dk[i], r = al * al + be * be;
        if (r > 9.f) {
            const float t = 3.f / std::sqrt(r);
            mk[i] = t * al * dk[i];
            mk[i + 1] = t * be * dk[i];
        }
    }
    Lut mid(4096, [&](float v) {
        const float x = v * 255.f;
        size_t i = 0;
        while (i + 2 < na && x > ax[i + 1]) i++;
        const float hseg = ax[i + 1] - ax[i], t = std::clamp((x - ax[i]) / hseg, 0.f, 1.f);
        const float t2 = t * t, t3 = t2 * t;
        const float y = (2 * t3 - 3 * t2 + 1) * ay[i] + (t3 - 2 * t2 + t) * hseg * mk[i] +
                        (-2 * t3 + 3 * t2) * ay[i + 1] + (t3 - t2) * hseg * mk[i + 1];
        return std::clamp(y / 255.f, 0.f, 1.f);
    });
    const auto tDen = ms(t0);
    float dec8[256];
    for (int i = 0; i < 256; i++) dec8[i] = srgbDec(i / 255.f);
    const Lut& enc = encLut();
    pfor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            const float dt = Y.at(x, y) - B.at(x, y);
            float y0 = std::clamp(Y.at(x, y) + SHARP * dt * (dt * dt / (dt * dt + tCore2)), 0.f, 255.f);
            float yy = gn > 1.001f ? lift(y0 / 255.f) * 255.f : y0;
            float cr = gn > 1.001f ? std::min(yy / std::max(y0, 1.f), 1.6f) : 1.f;
            yy = std::min(yy * lv, 255.f);
            cr *= lv;
            if (toneOn) {
                const float y1 = mid(yy / 255.f) * 255.f;
                cr *= std::min(y1 / std::max(yy, 1.f), 1.4f);
                yy = y1;
            }
            // chroma upsampled bilinearly (it was repeated 2x2, blocky colour edges)
            const float cxf = std::clamp((x - 0.5f) * 0.5f, 0.f, cw - 1.001f);
            const float cyf = std::clamp((y - 0.5f) * 0.5f, 0.f, ch - 1.001f);
            const int qx = (int)cxf, qy = (int)cyf;
            const float fx2 = cxf - qx, fy2 = cyf - qy;
            const size_t c00 = (size_t)qy * cw + qx, c10 = c00 + cw;
            const float u = ((1 - fy2) * ((1 - fx2) * Uc.d[c00] + fx2 * Uc.d[c00 + 1]) +
                             fy2 * ((1 - fx2) * Uc.d[c10] + fx2 * Uc.d[c10 + 1])) *
                            cr;
            const float v = ((1 - fy2) * ((1 - fx2) * Vc.d[c00] + fx2 * Vc.d[c00 + 1]) +
                             fy2 * ((1 - fx2) * Vc.d[c10] + fx2 * Vc.d[c10 + 1])) *
                            cr;
            int r = (int)std::lround(std::clamp(yy + 1.402f * v, 0.f, 255.f));
            int g = (int)std::lround(std::clamp(yy - 0.344136f * u - 0.714136f * v, 0.f, 255.f));
            int b = (int)std::lround(std::clamp(yy + 1.772f * u, 0.f, 255.f));
            if (cm) {
                // ColorCal (linear light): white balance gains, then the colour matrix toward the sensor's
                // calibrated colours (rows sum to one: white stays white). Never less colourful than
                // before the matrix: the true colours are duller than the look the owner wants
                // (2026-12-15), so the matrix moves only hue and lightness.
                const float lr = dec8[r] * cm[9], lg = dec8[g] * cm[10], lb = dec8[b] * cm[11];
                const float l0 = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb;
                float nr = cm[0] * lr + cm[1] * lg + cm[2] * lb;
                float ng = cm[3] * lr + cm[4] * lg + cm[5] * lb;
                float nb = cm[6] * lr + cm[7] * lg + cm[8] * lb;
                const float l1 = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb;
                const float c0 = (lr - l0) * (lr - l0) + (lg - l0) * (lg - l0) + (lb - l0) * (lb - l0);
                const float c1 = (nr - l1) * (nr - l1) + (ng - l1) * (ng - l1) + (nb - l1) * (nb - l1);
                if (c1 > 1e-12f) {
                    // never less colourful than before the matrix, then the camera's colour gain (cm[12],
                    // ColorCal: the look the owner wants), held inside the gamut (no channel below zero)
                    // ...as vibrance (2026-12-15, owner): whites and greys keep the tint the ISP left
                    // (a plain gain turned a cream cup yellow), and colours already strong are left
                    // alone (it burned a saturated orange to red, pushed a teal to green). The gain is
                    // full on soft colours (wood, skin, sky), relative chroma 0.3-0.6, and fades to
                    // none below 0.12 and above 1.2.
                    const float rel = std::sqrt(std::max(c0, c1)) / std::max(l1, 1e-4f);
                    const float up = std::clamp((rel - 0.12f) / (0.3f - 0.12f), 0.f, 1.f);
                    const float dn = std::clamp((1.2f - rel) / (1.2f - 0.6f), 0.f, 1.f);
                    const float vw = up * up * (3.f - 2.f * up) * dn * dn * (3.f - 2.f * dn);
                    float k = (c1 < c0 ? std::sqrt(c0 / c1) : 1.f) * (1.f + (cm[12] - 1.f) * vw);
                    const float lo = std::min({nr, ng, nb}) - l1;
                    if (lo < 0.f) k = std::min(k, std::max(1.f, 0.98f * l1 / -lo));
                    nr = l1 + (nr - l1) * k;
                    ng = l1 + (ng - l1) * k;
                    nb = l1 + (nb - l1) * k;
                }
                r = (int)std::lround(enc(std::max(nr, 0.f)) * 255.f);
                g = (int)std::lround(enc(std::max(ng, 0.f)) * 255.f);
                b = (int)std::lround(enc(std::max(nb, 0.f)) * 255.f);
            }
            px[(size_t)y * w + x] = (jint)(0xFF000000u | ((uint32_t)r << 16) | ((uint32_t)g << 8) | (uint32_t)b);
        }
    });
    char buf[1024];
    snprintf(buf, sizeof buf,
             "yuv merge frames=%d ref=%d sigma=%.2f (in-frame %.2f) tileWeight=[%s] effective=%.2f noise left luma "
             "%.2f (coarse %.2f) ->%.2f chroma coarse %.2f/%.2f by level [%s] gain=%.2f denoise x%.2f/x%.2f "
             "levels=%.2f tone black %.0f>%.0f mid %.0f>%.0f p95 %.0f>%.0f (median %.0f p99.5 %.0f) align=%ld "
             "merge=%ld planes=%ld stats=%ld luma=%ld chroma=%ld denoise=%ld total=%ld ms threads=%u",
             nf, ref, sigma, sigmaIn, tws.c_str(), effMed, nLuma, nY2.second, nLumaAfter, nU, nV, bandLog.c_str(), gn,
             amp, ampC, lv, x02, t02, xmd, tmd, x95, t95, ymed, yhi, (long)tAlign, (long)tMerge, (long)tPre,
             (long)tStat, (long)tLuma, (long)tChroma, (long)tDen, (long)ms(t0), std::thread::hardware_concurrency());
    return std::string(buf);
}

extern "C" JNIEXPORT jstring JNICALL Java_app_gpcam_NativePipeline_mergeYuv(JNIEnv* env, jobject, jlongArray jframes,
                                                                            jint w, jint h, jint ref, jfloat gain,
                                                                            jfloatArray jcolour, jintArray jpixels) {
    const int nf = env->GetArrayLength(jframes);
    std::vector<jlong> hs(nf);
    env->GetLongArrayRegion(jframes, 0, nf, hs.data());
    jint* px = env->GetIntArrayElements(jpixels, nullptr);
    float cm[13] = {1, 0, 0, 0, 1, 0, 0, 0, 1, 1, 1, 1, 1};
    const int nCm = jcolour != nullptr ? env->GetArrayLength(jcolour) : 0;
    const bool hasCm = nCm == 9 || nCm == 12 || nCm == 13;
    if (hasCm) env->GetFloatArrayRegion(jcolour, 0, nCm, cm);
    const std::string log = mergeYuvCore(hs, w, h, ref, gain, hasCm ? cm : nullptr, px);
    env->ReleaseIntArrayElements(jpixels, px, 0);
    return env->NewStringUTF(log.c_str());
}

// Postview: one ISP frame (copyYuv layout) to ARGB, every step-th pixel, BT.601 full range as the merge.
extern "C" JNIEXPORT void JNICALL Java_app_gpcam_NativePipeline_yuvPreview(JNIEnv* env, jobject, jlong handle, jint w,
                                                                           jint h, jint step, jintArray jpixels) {
    const uint8_t* yp = reinterpret_cast<const uint8_t*>(handle);
    if (yp == nullptr || step < 1) return;
    const uint8_t* uvp = yp + (size_t)w * h;
    const int cw = w / 2, ch = h / 2, ow = w / step, oh = h / step;
    jint* px = env->GetIntArrayElements(jpixels, nullptr);
    pfor(oh, [&](int r) {
        const int Y = r * step;
        for (int c = 0; c < ow; c++) {
            const int X = c * step;
            const float yy = yp[(size_t)Y * w + X];
            const uint8_t* q = uvp + ((size_t)std::min(Y >> 1, ch - 1) * cw + std::min(X >> 1, cw - 1)) * 2;
            const float u = q[0] - 128.f, v = q[1] - 128.f;
            const int rr = (int)std::lround(std::clamp(yy + 1.402f * v, 0.f, 255.f));
            const int gg = (int)std::lround(std::clamp(yy - 0.344136f * u - 0.714136f * v, 0.f, 255.f));
            const int bb = (int)std::lround(std::clamp(yy + 1.772f * u, 0.f, 255.f));
            px[(size_t)r * ow + c] = (jint)(0xFF000000u | ((uint32_t)rr << 16) | ((uint32_t)gg << 8) | (uint32_t)bb);
        }
    });
    env->ReleaseIntArrayElements(jpixels, px, 0);
}

extern "C" JNIEXPORT void JNICALL Java_app_gpcam_NativePipeline_freeRaw(JNIEnv*, jobject, jlong handle) {
    delete[] reinterpret_cast<uint16_t*>(handle);
}
