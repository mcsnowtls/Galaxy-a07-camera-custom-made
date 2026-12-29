#include "yuv_compute_engine.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <limits>
#include <thread>
#include <vector>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define HELIORAW_HAS_NEON 1
#else
#define HELIORAW_HAS_NEON 0
#endif

namespace helioraw {
namespace {

struct GrayPlane {
    int w = 0;
    int h = 0;
    std::vector<float> data;
};

struct MotionVec {
    int dx = 0;
    int dy = 0;
};

static inline float clampf(float v, float lo, float hi) {
    return std::max(lo, std::min(hi, v));
}

static const float* srgbToLinearLut() {
    static float lut[256];
    static bool initialized = false;
    if (!initialized) {
        for (int i = 0; i < 256; ++i) {
            float s = static_cast<float>(i) / 255.0f;
            lut[i] = (s <= 0.04045f)
                ? (s / 12.92f)
                : std::pow((s + 0.055f) / 1.055f, 2.4f);
        }
        initialized = true;
    }
    return lut;
}

static inline uint8_t linearToSrgb8(float v) {
    v = clampf(v, 0.0f, 1.0f);
    float s = (v <= 0.0031308f)
        ? (12.92f * v)
        : (1.055f * std::pow(v, 1.0f / 2.4f) - 0.055f);
    return static_cast<uint8_t>(std::lround(clampf(s * 255.0f, 0.0f, 255.0f)));
}

// Camera2 YUV_420_888 uses JFIF full-range BT.601 coefficients
static inline void jfifYuvToSrgbFloat(float y, float u, float v, float& r, float& g, float& b) {
    float cb = u - 128.0f;
    float cr = v - 128.0f;
    r = clampf((y + 1.402f * cr) / 255.0f, 0.0f, 1.0f);
    g = clampf((y - 0.34414f * cb - 0.71414f * cr) / 255.0f, 0.0f, 1.0f);
    b = clampf((y + 1.772f * cb) / 255.0f, 0.0f, 1.0f);
}

static inline float srgbFloatToLinear(float s) {
    s = clampf(s, 0.0f, 1.0f);
    return (s <= 0.04045f)
        ? (s / 12.92f)
        : std::pow((s + 0.055f) / 1.055f, 2.4f);
}

static GrayPlane downsampleY2x(const uint8_t* yPlane, int width, int height) {
    GrayPlane out;
    out.w = std::max(1, width / 2);
    out.h = std::max(1, height / 2);
    out.data.resize(static_cast<size_t>(out.w) * out.h);

    for (int y = 0; y < out.h; ++y) {
        const uint8_t* r0 = yPlane + static_cast<size_t>(2 * y) * width;
        const uint8_t* r1 = yPlane + static_cast<size_t>(std::min(height - 1, 2 * y + 1)) * width;
        float* dst = out.data.data() + static_cast<size_t>(y) * out.w;
        for (int x = 0; x < out.w; ++x) {
            int x0 = 2 * x;
            int x1 = std::min(width - 1, x0 + 1);
            dst[x] = 0.25f * (
                static_cast<float>(r0[x0]) +
                static_cast<float>(r0[x1]) +
                static_cast<float>(r1[x0]) +
                static_cast<float>(r1[x1])
            );
        }
    }
    return out;
}

static GrayPlane downsample2x(const GrayPlane& src) {
    GrayPlane dst;
    dst.w = std::max(1, src.w / 2);
    dst.h = std::max(1, src.h / 2);
    dst.data.resize(static_cast<size_t>(dst.w) * dst.h);

    for (int y = 0; y < dst.h; ++y) {
        int y0 = std::min(src.h - 1, 2 * y);
        int y1 = std::min(src.h - 1, 2 * y + 1);
        const float* r0 = src.data.data() + static_cast<size_t>(y0) * src.w;
        const float* r1 = src.data.data() + static_cast<size_t>(y1) * src.w;
        float* o = dst.data.data() + static_cast<size_t>(y) * dst.w;
        for (int x = 0; x < dst.w; ++x) {
            int x0 = std::min(src.w - 1, 2 * x);
            int x1 = std::min(src.w - 1, 2 * x + 1);
            o[x] = 0.25f * (r0[x0] + r0[x1] + r1[x0] + r1[x1]);
        }
    }
    return dst;
}

static double computeYSharpness(const uint8_t* yPlane, int width, int height) {
    int x0 = (width / 4) & ~1;
    int y0 = (height / 4) & ~1;
    int x1 = (3 * width / 4) & ~1;
    int y1 = (3 * height / 4) & ~1;

    double sum = 0.0, sumSq = 0.0;
    int64_t count = 0;

    auto quad = [&](int x, int y) -> double {
        return 0.25 * (
            static_cast<double>(yPlane[static_cast<size_t>(y) * width + x]) +
            static_cast<double>(yPlane[static_cast<size_t>(y) * width + x + 1]) +
            static_cast<double>(yPlane[static_cast<size_t>(y + 1) * width + x]) +
            static_cast<double>(yPlane[static_cast<size_t>(y + 1) * width + x + 1])
        );
    };

    for (int y = y0 + 2; y < y1 - 2; y += 4) {
        for (int x = x0 + 2; x < x1 - 2; x += 4) {
            double c = quad(x, y);
            double lap = 4.0 * c - quad(x - 2, y) - quad(x + 2, y) - quad(x, y - 2) - quad(x, y + 2);
            sum += lap;
            sumSq += lap * lap;
            ++count;
        }
    }
    if (count < 2) return 0.0;
    double mean = sum / count;
    return (sumSq / count) - (mean * mean);
}

static float tileDistanceL1(
    const GrayPlane& ref,
    const GrayPlane& alt,
    int rx, int ry,
    int ax, int ay,
    int tileSize
) {
    float err = 0.0f;
    for (int dy = 0; dy < tileSize; ++dy) {
        int py0 = ry + dy;
        int py1 = ay + dy;
        if (py0 < 0 || py0 >= ref.h || py1 < 0 || py1 >= alt.h) continue;
        const float* pr = ref.data.data() + static_cast<size_t>(py0) * ref.w + rx;
        const float* pa = alt.data.data() + static_cast<size_t>(py1) * alt.w + ax;

        int dx = 0;
#if HELIORAW_HAS_NEON
        float32x4_t vacc = vdupq_n_f32(0.0f);
        for (; dx + 4 <= tileSize; dx += 4) {
            vacc = vaddq_f32(vacc, vabdq_f32(vld1q_f32(pr + dx), vld1q_f32(pa + dx)));
        }
        err += vaddvq_f32(vacc);
#endif
        for (; dx < tileSize; ++dx) {
            err += std::fabs(pr[dx] - pa[dx]);
        }
    }
    return err / static_cast<float>(tileSize * tileSize);
}

static std::vector<MotionVec> alignPyramid(
    const std::vector<GrayPlane>& refPyr,
    const std::vector<GrayPlane>& altPyr,
    int tileSize,
    int& outTilesX,
    int& outTilesY
) {
    const int levels = static_cast<int>(refPyr.size());
    std::vector<MotionVec> prevFlow;
    int prevTx = 0, prevTy = 0;

    for (int lvl = levels - 1; lvl >= 0; --lvl) {
        const GrayPlane& ref = refPyr[lvl];
        const GrayPlane& alt = altPyr[lvl];
        const int tx = std::max(1, ref.w / tileSize);
        const int ty = std::max(1, ref.h / tileSize);
        const int radius = (lvl == levels - 1) ? 8 : (lvl == 0 ? 3 : 4);

        std::vector<MotionVec> flow(static_cast<size_t>(tx) * ty);

        for (int j = 0; j < ty; ++j) {
            int ry = j * tileSize;
            for (int i = 0; i < tx; ++i) {
                int rx = i * tileSize;
                MotionVec init{0, 0};
                if (!prevFlow.empty()) {
                    float bestInitErr = std::numeric_limits<float>::max();
                    int cx = std::min(prevTx - 1, i / 2);
                    int cy = std::min(prevTy - 1, j / 2);
                    const int cand[3][2] = {
                        {cx, cy},
                        {std::min(prevTx - 1, cx + 1), cy},
                        {cx, std::min(prevTy - 1, cy + 1)}
                    };
                    for (int c = 0; c < 3; ++c) {
                        MotionVec mv = prevFlow[static_cast<size_t>(cand[c][1]) * prevTx + cand[c][0]];
                        int sx = mv.dx * 2;
                        int sy = mv.dy * 2;
                        if (rx + sx < 0 || ry + sy < 0 ||
                            rx + sx + tileSize > alt.w || ry + sy + tileSize > alt.h) continue;
                        float d = tileDistanceL1(ref, alt, rx, ry, rx + sx, ry + sy, tileSize);
                        if (d < bestInitErr) {
                            bestInitErr = d;
                            init = {sx, sy};
                        }
                    }
                }

                float bestErr = std::numeric_limits<float>::max();
                MotionVec bestMv = init;
                for (int sy = init.dy - radius; sy <= init.dy + radius; ++sy) {
                    int ay = ry + sy;
                    if (ay < 0 || ay + tileSize > alt.h) continue;
                    for (int sx = init.dx - radius; sx <= init.dx + radius; ++sx) {
                        int ax = rx + sx;
                        if (ax < 0 || ax + tileSize > alt.w) continue;
                        float d = tileDistanceL1(ref, alt, rx, ry, ax, ay, tileSize);
                        if (d < bestErr) {
                            bestErr = d;
                            bestMv = {sx, sy};
                        }
                    }
                }
                flow[static_cast<size_t>(j) * tx + i] = bestMv;
            }
        }
        prevFlow = std::move(flow);
        prevTx = tx;
        prevTy = ty;
    }

    outTilesX = prevTx;
    outTilesY = prevTy;
    return prevFlow;
}

// Identical bilateral local tone mapper as hdr_plus_engine.cpp — zero sharpening
static void reduceYuvChromaNoise(std::vector<float>& rgb, int w, int h, float iso, float strengthScale) {
    // Luma-guided chroma denoising for YUV-only sensors, including the front camera.
    // The rolling-row implementation avoids a full-frame scratch allocation.
    const float strength = clampf((iso - 180.0f) / 1800.0f, 0.0f, 0.42f) * clampf(strengthScale, 0.0f, 1.25f);
    if (strength < 0.02f || w < 3 || h < 3) return;
    struct Row {
        std::vector<float> y, cb, cr;
        explicit Row(int width) : y(width), cb(width), cr(width) {}
    };
    auto load = [&](int row, Row& out) {
        const size_t base = static_cast<size_t>(row) * w * 3;
        for (int x = 0; x < w; ++x) {
            const float r = rgb[base + 3 * x];
            const float g = rgb[base + 3 * x + 1];
            const float b = rgb[base + 3 * x + 2];
            const float yv = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            out.y[x] = yv;
            out.cb[x] = (b - yv) * 0.5389f;
            out.cr[x] = (r - yv) * 0.6350f;
        }
    };
    Row prev(w), curr(w), next(w);
    load(0, prev); load(1, curr); load(2, next);
    for (int y = 1; y < h - 1; ++y) {
        for (int x = 1; x < w - 1; ++x) {
            const float centerY = curr.y[x];
            float cbSum = 0.0f, crSum = 0.0f, weightSum = 0.0f;
            for (int dy = -1; dy <= 1; ++dy) {
                const Row& row = dy < 0 ? prev : (dy > 0 ? next : curr);
                for (int dx = -1; dx <= 1; ++dx) {
                    const int xx = x + dx;
                    const float diff = std::fabs(row.y[xx] - centerY);
                    const float spatial = (dx == 0 && dy == 0) ? 1.0f : ((dx == 0 || dy == 0) ? 0.72f : 0.5f);
                    const float wt = spatial * std::exp(-diff * 10.0f);
                    cbSum += row.cb[xx] * wt;
                    crSum += row.cr[xx] * wt;
                    weightSum += wt;
                }
            }
            const float cb = curr.cb[x] * (1.0f - strength) + (cbSum / weightSum) * strength;
            const float cr = curr.cr[x] * (1.0f - strength) + (crSum / weightSum) * strength;
            const float yv = centerY;
            const float r = yv + cr / 0.6350f;
            const float b = yv + cb / 0.5389f;
            const float g = (yv - 0.2126f * r - 0.0722f * b) / 0.7152f;
            const size_t i = (static_cast<size_t>(y) * w + x) * 3;
            rgb[i] = std::max(0.0f, r);
            rgb[i + 1] = std::max(0.0f, g);
            rgb[i + 2] = std::max(0.0f, b);
        }
        if (y + 2 < h) {
            prev.y.swap(curr.y); prev.cb.swap(curr.cb); prev.cr.swap(curr.cr);
            curr.y.swap(next.y); curr.cb.swap(next.cb); curr.cr.swap(next.cr);
            load(y + 2, next);
        }
    }
}

static void bilateralToneMap(
    std::vector<float>& linearRgb,
    int w,
    int h,
    float shadowLift,
    float highlightCompress,
    float chromaNoiseScale
) {
    const size_t nPix = static_cast<size_t>(w) * h;
    std::vector<float> logY(nPix);
    for (size_t i = 0; i < nPix; ++i) {
        float y = 0.2126f * linearRgb[3 * i] +
                  0.7152f * linearRgb[3 * i + 1] +
                  0.0722f * linearRgb[3 * i + 2];
        logY[i] = std::log2(std::max(y, 1e-5f));
    }

    const int ds = 4;
    const int sw = std::max(1, w / ds);
    const int sh = std::max(1, h / ds);
    std::vector<float> small(static_cast<size_t>(sw) * sh, 0.0f);
    for (int y = 0; y < sh; ++y) {
        for (int x = 0; x < sw; ++x) {
            small[static_cast<size_t>(y) * sw + x] = logY[static_cast<size_t>(y * ds) * w + (x * ds)];
        }
    }

    std::vector<float> tmp(small.size(), 0.0f);
    const int r = 6;
    for (int y = 0; y < sh; ++y) {
        const float* row = small.data() + static_cast<size_t>(y) * sw;
        float* dst = tmp.data() + static_cast<size_t>(y) * sw;
        for (int x = 0; x < sw; ++x) {
            float acc = 0.0f, wSum = 0.0f, center = row[x];
            for (int k = -r; k <= r; ++k) {
                int xx = std::clamp(x + k, 0, sw - 1);
                float diff = row[xx] - center;
                float wt = std::exp(-(diff * diff) * 0.35f);
                acc += row[xx] * wt;
                wSum += wt;
            }
            dst[x] = acc / wSum;
        }
    }

    std::vector<float> base(small.size(), 0.0f);
    for (int y = 0; y < sh; ++y) {
        for (int x = 0; x < sw; ++x) {
            float acc = 0.0f, wSum = 0.0f;
            float center = tmp[static_cast<size_t>(y) * sw + x];
            for (int k = -r; k <= r; ++k) {
                int yy = std::clamp(y + k, 0, sh - 1);
                float val = tmp[static_cast<size_t>(yy) * sw + x];
                float diff = val - center;
                float wt = std::exp(-(diff * diff) * 0.35f);
                acc += val * wt;
                wSum += wt;
            }
            base[static_cast<size_t>(y) * sw + x] = acc / wSum;
        }
    }

    for (int y = 0; y < h; ++y) {
        int sy = std::min(sh - 1, y / ds);
        for (int x = 0; x < w; ++x) {
            int sx = std::min(sw - 1, x / ds);
            size_t i = static_cast<size_t>(y) * w + x;
            float origY = std::max(
                1e-5f,
                0.2126f * linearRgb[3 * i] +
                0.7152f * linearRgb[3 * i + 1] +
                0.0722f * linearRgb[3 * i + 2]
            );
            float b = base[static_cast<size_t>(sy) * sw + sx];
            float detail = logY[i] - b;
            float liftFactor = clampf(1.0f - shadowLift * 0.42f, 0.45f, 1.0f);
            float targetBase = (b + 2.0f) * liftFactor - 2.0f;
            float mappedY = std::pow(2.0f, targetBase + detail);

            float k = clampf(highlightCompress, 0.1f, 2.0f);
            mappedY = mappedY / (1.0f + mappedY * (k * 0.35f)) * (1.0f + k * 0.35f);

            float gain = clampf(mappedY / origY, 0.0f, 8.0f);
            linearRgb[3 * i]     = clampf(linearRgb[3 * i] * gain, 0.0f, 1.0f);
            linearRgb[3 * i + 1] = clampf(linearRgb[3 * i + 1] * gain, 0.0f, 1.0f);
            linearRgb[3 * i + 2] = clampf(linearRgb[3 * i + 2] * gain, 0.0f, 1.0f);
        }
    }
}

static void suppressRgbHotPixels(std::vector<float>& rgb, int w, int h) {
    if (w <= 4 || h <= 4) return;
    std::vector<float> copy = rgb;
    const float thresh = 0.12f;
    for (int y = 2; y < h - 2; ++y) {
        for (int x = 2; x < w - 2; ++x) {
            size_t cIdx = (static_cast<size_t>(y) * w + x) * 3;
            size_t n0 = (static_cast<size_t>(y - 1) * w + x) * 3;
            size_t n1 = (static_cast<size_t>(y + 1) * w + x) * 3;
            size_t n2 = (static_cast<size_t>(y) * w + (x - 1)) * 3;
            size_t n3 = (static_cast<size_t>(y) * w + (x + 1)) * 3;
            for (int ch = 0; ch < 3; ++ch) {
                float c = copy[cIdx + ch];
                float maxNb = std::max(std::max(copy[n0 + ch], copy[n1 + ch]),
                                       std::max(copy[n2 + ch], copy[n3 + ch]));
                float avgNb = 0.25f * (copy[n0 + ch] + copy[n1 + ch] + copy[n2 + ch] + copy[n3 + ch]);
                if (c > maxNb + thresh && c > avgNb * 2.0f) {
                    rgb[cIdx + ch] = avgNb;
                }
            }
        }
    }
}

} // namespace

void convertYuv420ToSrgb(
    const YuvFrameView& frame,
    int width,
    int height,
    uint8_t* outRgb
) {
    const int cw = (width + 1) / 2;
    const int ch = (height + 1) / 2;
    for (int y = 0; y < height; ++y) {
        const uint8_t* yRow = frame.y + static_cast<size_t>(y) * width;
        const int cy = std::min(ch - 1, y / 2);
        const uint8_t* uRow = frame.u + static_cast<size_t>(cy) * cw;
        const uint8_t* vRow = frame.v + static_cast<size_t>(cy) * cw;
        uint8_t* dst = outRgb + static_cast<size_t>(y) * width * 3;
        for (int x = 0; x < width; ++x) {
            const int cx = std::min(cw - 1, x / 2);
            float r, g, b;
            jfifYuvToSrgbFloat(
                static_cast<float>(yRow[x]),
                static_cast<float>(uRow[cx]),
                static_cast<float>(vRow[cx]),
                r, g, b
            );
            dst[3 * x]     = static_cast<uint8_t>(std::lround(r * 255.0f));
            dst[3 * x + 1] = static_cast<uint8_t>(std::lround(g * 255.0f));
            dst[3 * x + 2] = static_cast<uint8_t>(std::lround(b * 255.0f));
        }
    }
}

YuvHdrResult mergeHdrPlusYuvBurst(
    const std::vector<YuvFrameView>& frames,
    int width,
    int height,
    float iso,
    float shadowLiftStrength,
    float highlightCompress,
    float chromaNoiseScale
) {
    YuvHdrResult result;
    const int n = static_cast<int>(frames.size());
    if (n <= 0 || width <= 0 || height <= 0) return result;

    const size_t nPix = static_cast<size_t>(width) * height;
    result.rgb.resize(nPix * 3);

    if (n == 1) {
        convertYuv420ToSrgb(frames[0], width, height, result.rgb.data());
        result.referenceIndex = 0;
        result.framesUsed = 1;
        return result;
    }

    int refIdx = 0;
    double bestSharp = -1.0;
    for (int i = 0; i < std::min(3, n); ++i) {
        double s = computeYSharpness(frames[i].y, width, height);
        if (s > bestSharp) {
            bestSharp = s;
            refIdx = i;
        }
    }
    result.referenceIndex = refIdx;

    const int pyrLevels = 4;
    std::vector<std::vector<GrayPlane>> pyramids(n);
    for (int i = 0; i < n; ++i) {
        pyramids[i].reserve(pyrLevels);
        pyramids[i].push_back(downsampleY2x(frames[i].y, width, height));
        for (int l = 1; l < pyrLevels; ++l) {
            pyramids[i].push_back(downsample2x(pyramids[i].back()));
        }
    }

    const int cw = (width + 1) / 2;
    const int ch = (height + 1) / 2;
    const size_t nChroma = static_cast<size_t>(cw) * ch;

    std::vector<float> yAcc(nPix, 0.0f);
    std::vector<float> yW(nPix, 1.0f);
    std::vector<float> uAcc(nChroma, 0.0f);
    std::vector<float> vAcc(nChroma, 0.0f);
    std::vector<float> cW(nChroma, 1.0f);

    const YuvFrameView& ref = frames[refIdx];
    for (size_t i = 0; i < nPix; ++i) yAcc[i] = static_cast<float>(ref.y[i]);
    for (size_t i = 0; i < nChroma; ++i) {
        uAcc[i] = static_cast<float>(ref.u[i]);
        vAcc[i] = static_cast<float>(ref.v[i]);
    }

    const float isoGain = std::max(0.25f, iso / 100.0f);
    const float shotCoeff = 0.25f * isoGain;
    const float readVar = (2.2f * isoGain) * (2.2f * isoGain);

    const int tileHalf = 16;
    const int tileFull = 32;
    double totalDisp = 0.0;
    int totalVecs = 0;
    int used = 1;

    for (int k = 0; k < n; ++k) {
        if (k == refIdx) continue;
        int tx = 0, ty = 0;
        std::vector<MotionVec> flow = alignPyramid(pyramids[refIdx], pyramids[k], tileHalf, tx, ty);
        const YuvFrameView& alt = frames[k];

        for (int j = 0; j < ty; ++j) {
            int yStart = j * tileFull;
            int yEnd = std::min(height, yStart + tileFull);
            int cyStart = j * tileHalf;
            int cyEnd = std::min(ch, cyStart + tileHalf);

            for (int i = 0; i < tx; ++i) {
                int xStart = i * tileFull;
                int xEnd = std::min(width, xStart + tileFull);
                int cxStart = i * tileHalf;
                int cxEnd = std::min(cw, cxStart + tileHalf);

                MotionVec mv = flow[static_cast<size_t>(j) * tx + i];
                int dx = mv.dx * 2;
                int dy = mv.dy * 2;
                totalDisp += std::hypot(static_cast<double>(dx), static_cast<double>(dy));
                ++totalVecs;

                double rmsSum = 0.0, diffSum = 0.0;
                int cnt = 0;
                for (int y = yStart; y < yEnd; y += 2) {
                    int ay = y + dy;
                    if (ay < 0 || ay >= height) continue;
                    const uint8_t* rRow = ref.y + static_cast<size_t>(y) * width;
                    const uint8_t* aRow = alt.y + static_cast<size_t>(ay) * width;
                    for (int x = xStart; x < xEnd; x += 2) {
                        int ax = x + dx;
                        if (ax < 0 || ax >= width) continue;
                        float rv = static_cast<float>(rRow[x]);
                        float av = static_cast<float>(aRow[ax]);
                        float d = rv - av;
                        rmsSum += rv * rv;
                        diffSum += d * d;
                        ++cnt;
                    }
                }
                if (cnt < 8) continue;
                float rms = static_cast<float>(std::sqrt(rmsSum / cnt));
                float mse = static_cast<float>(diffSum / cnt);
                float expectedVar = std::max(8.0f, shotCoeff * rms + readVar);
                float ratio = mse / (expectedVar * 3.5f);
                float tileWt = 1.0f / (1.0f + ratio * ratio);
                if (tileWt < 0.08f) continue;

                for (int y = yStart; y < yEnd; ++y) {
                    int ay = y + dy;
                    if (ay < 0 || ay >= height) continue;
                    const uint8_t* aRow = alt.y + static_cast<size_t>(ay) * width;
                    float* dstAcc = yAcc.data() + static_cast<size_t>(y) * width;
                    float* dstW = yW.data() + static_cast<size_t>(y) * width;
                    for (int x = xStart; x < xEnd; ++x) {
                        int ax = x + dx;
                        if (ax < 0 || ax >= width) continue;
                        dstAcc[x] += static_cast<float>(aRow[ax]) * tileWt;
                        dstW[x] += tileWt;
                    }
                }

                for (int cy = cyStart; cy < cyEnd; ++cy) {
                    int acy = cy + mv.dy;
                    if (acy < 0 || acy >= ch) continue;
                    const uint8_t* auRow = alt.u + static_cast<size_t>(acy) * cw;
                    const uint8_t* avRow = alt.v + static_cast<size_t>(acy) * cw;
                    float* dstU = uAcc.data() + static_cast<size_t>(cy) * cw;
                    float* dstV = vAcc.data() + static_cast<size_t>(cy) * cw;
                    float* dstCW = cW.data() + static_cast<size_t>(cy) * cw;
                    for (int cx = cxStart; cx < cxEnd; ++cx) {
                        int acx = cx + mv.dx;
                        if (acx < 0 || acx >= cw) continue;
                        dstU[cx] += static_cast<float>(auRow[acx]) * tileWt;
                        dstV[cx] += static_cast<float>(avRow[acx]) * tileWt;
                        dstCW[cx] += tileWt;
                    }
                }
            }
        }
        ++used;
    }

    std::vector<std::vector<GrayPlane>>().swap(pyramids);

    std::vector<float> linearRgb(nPix * 3, 0.0f);
    for (int y = 0; y < height; ++y) {
        const int cy = std::min(ch - 1, y / 2);
        for (int x = 0; x < width; ++x) {
            const int cx = std::min(cw - 1, x / 2);
            size_t yi = static_cast<size_t>(y) * width + x;
            size_t ci = static_cast<size_t>(cy) * cw + cx;
            float my = yAcc[yi] / std::max(1.0f, yW[yi]);
            float mu = uAcc[ci] / std::max(1.0f, cW[ci]);
            float mv = vAcc[ci] / std::max(1.0f, cW[ci]);

            float sr, sg, sb;
            jfifYuvToSrgbFloat(my, mu, mv, sr, sg, sb);
            linearRgb[3 * yi]     = srgbFloatToLinear(sr);
            linearRgb[3 * yi + 1] = srgbFloatToLinear(sg);
            linearRgb[3 * yi + 2] = srgbFloatToLinear(sb);
        }
    }

    std::vector<float>().swap(yAcc);
    std::vector<float>().swap(yW);
    std::vector<float>().swap(uAcc);
    std::vector<float>().swap(vAcc);
    std::vector<float>().swap(cW);

    reduceYuvChromaNoise(linearRgb, width, height, iso, chromaNoiseScale);
    bilateralToneMap(linearRgb, width, height, shadowLiftStrength, highlightCompress);

    for (size_t i = 0; i < nPix * 3; ++i) {
        result.rgb[i] = linearToSrgb8(linearRgb[i]);
    }

    result.framesUsed = used;
    result.meanDisplacementPx = totalVecs > 0 ? static_cast<float>(totalDisp / totalVecs) : 0.0f;
    return result;
}

LongExposureYuvStacker::LongExposureYuvStacker(int width, int height, int mode)
    : mWidth(width),
      mHeight(height),
      mMode(mode),
      mAccumLinearRgb(static_cast<size_t>(width) * height * 3, 0.0f) {}

void LongExposureYuvStacker::accumulateFrame(const YuvFrameView& frame) {
    const float* lut = srgbToLinearLut();
    const int cw = (mWidth + 1) / 2;
    const int ch = (mHeight + 1) / 2;

    const unsigned int numThreads = std::max(1u, std::min(4u, std::thread::hardware_concurrency()));
    std::vector<std::thread> workers;
    workers.reserve(numThreads);

    auto worker = [&](int yStart, int yEnd) {
        for (int y = yStart; y < yEnd; ++y) {
            const uint8_t* yRow = frame.y + static_cast<size_t>(y) * mWidth;
            const int cy = std::min(ch - 1, y / 2);
            const uint8_t* uRow = frame.u + static_cast<size_t>(cy) * cw;
            const uint8_t* vRow = frame.v + static_cast<size_t>(cy) * cw;
            float* dst = mAccumLinearRgb.data() + static_cast<size_t>(y) * mWidth * 3;

            for (int x = 0; x < mWidth; ++x) {
                const int cx = std::min(cw - 1, x / 2);
                float sr, sg, sb;
                jfifYuvToSrgbFloat(
                    static_cast<float>(yRow[x]),
                    static_cast<float>(uRow[cx]),
                    static_cast<float>(vRow[cx]),
                    sr, sg, sb
                );
                float lr = lut[std::clamp(static_cast<int>(sr * 255.0f + 0.5f), 0, 255)];
                float lg = lut[std::clamp(static_cast<int>(sg * 255.0f + 0.5f), 0, 255)];
                float lb = lut[std::clamp(static_cast<int>(sb * 255.0f + 0.5f), 0, 255)];

                size_t o = static_cast<size_t>(x) * 3;
                if (mMode == 0) {
                    dst[o]     += lr;
                    dst[o + 1] += lg;
                    dst[o + 2] += lb;
                } else {
                    dst[o]     = std::max(dst[o], lr);
                    dst[o + 1] = std::max(dst[o + 1], lg);
                    dst[o + 2] = std::max(dst[o + 2], lb);
                }
            }
        }
    };

    int rowsPer = (mHeight + static_cast<int>(numThreads) - 1) / static_cast<int>(numThreads);
    for (unsigned int t = 0; t < numThreads; ++t) {
        int ys = static_cast<int>(t) * rowsPer;
        int ye = std::min(mHeight, ys + rowsPer);
        if (ys < ye) workers.emplace_back(worker, ys, ye);
    }
    for (auto& th : workers) th.join();

    ++mFrameCount;
}

void LongExposureYuvStacker::finalize(uint8_t* outRgb, bool suppressHotPixels) const {
    const size_t n = static_cast<size_t>(mWidth) * mHeight * 3;
    const float invN = (mMode == 0 && mFrameCount > 0)
        ? (1.0f / static_cast<float>(mFrameCount))
        : 1.0f;

    std::vector<float> linear(n);
    for (size_t i = 0; i < n; ++i) {
        linear[i] = clampf(mAccumLinearRgb[i] * invN, 0.0f, 1.0f);
    }

    if (suppressHotPixels) {
        suppressRgbHotPixels(linear, mWidth, mHeight);
    }

    for (size_t i = 0; i < n; ++i) {
        outRgb[i] = linearToSrgb8(linear[i]);
    }
}

void LongExposureYuvStacker::buildPreview(uint8_t* outRgba, int previewW, int previewH) const {
    const float invN = (mMode == 0 && mFrameCount > 0)
        ? (1.0f / static_cast<float>(mFrameCount))
        : 1.0f;

    for (int py = 0; py < previewH; ++py) {
        int sy = std::min(mHeight - 1, (py * mHeight) / previewH);
        for (int px = 0; px < previewW; ++px) {
            int sx = std::min(mWidth - 1, (px * mWidth) / previewW);
            size_t si = (static_cast<size_t>(sy) * mWidth + sx) * 3;
            size_t o = (static_cast<size_t>(py) * previewW + px) * 4;
            outRgba[o]     = linearToSrgb8(mAccumLinearRgb[si] * invN);
            outRgba[o + 1] = linearToSrgb8(mAccumLinearRgb[si + 1] * invN);
            outRgba[o + 2] = linearToSrgb8(mAccumLinearRgb[si + 2] * invN);
            outRgba[o + 3] = 255;
        }
    }
}

} // namespace helioraw
