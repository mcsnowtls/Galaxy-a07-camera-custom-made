#include "hdr_plus_engine.h"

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

static inline int cfaChannel(int x, int y, int cfaPattern) {
    // Returns 0=R, 1=G0, 2=G1, 3=B
    int idx = ((y & 1) << 1) | (x & 1);
    switch (cfaPattern) {
        case 0: return idx; // RGGB
        case 1: { // GRBG (Camera 0 on Galaxy A07)
            static const int map[4] = {1, 0, 3, 2};
            return map[idx];
        }
        case 2: { // GBRG
            static const int map[4] = {1, 3, 0, 2};
            return map[idx];
        }
        case 3: { // BGGR
            static const int map[4] = {3, 1, 2, 0};
            return map[idx];
        }
        default: return idx;
    }
}

static GrayPlane downsampleBayerToGray(
    const uint16_t* raw,
    int width,
    int height,
    int stridePx,
    const float blackLevel[4]
) {
    GrayPlane out;
    out.w = width / 2;
    out.h = height / 2;
    out.data.resize(static_cast<size_t>(out.w) * out.h);
    const float avgBlack = 0.25f * (blackLevel[0] + blackLevel[1] + blackLevel[2] + blackLevel[3]);

    for (int y = 0; y < out.h; ++y) {
        const uint16_t* r0 = raw + static_cast<size_t>(2 * y) * stridePx;
        const uint16_t* r1 = raw + static_cast<size_t>(2 * y + 1) * stridePx;
        float* dst = out.data.data() + static_cast<size_t>(y) * out.w;

        int x = 0;
#if HELIORAW_HAS_NEON
        float32x4_t vBlack = vdupq_n_f32(avgBlack);
        float32x4_t vScale = vdupq_n_f32(0.25f);
        float32x4_t vZero = vdupq_n_f32(0.0f);
        for (; x + 4 <= out.w; x += 4) {
            uint16x8_t p0 = vld1q_u16(r0 + 2 * x);
            uint16x8_t p1 = vld1q_u16(r1 + 2 * x);
            uint32x4_t sum = vaddq_u32(vpaddlq_u16(p0), vpaddlq_u16(p1));
            float32x4_t fsum = vmulq_f32(vcvtq_f32_u32(sum), vScale);
            vst1q_f32(dst + x, vmaxq_f32(vsubq_f32(fsum, vBlack), vZero));
        }
#endif
        for (; x < out.w; ++x) {
            float v = 0.25f * (
                static_cast<float>(r0[2 * x]) +
                static_cast<float>(r0[2 * x + 1]) +
                static_cast<float>(r1[2 * x]) +
                static_cast<float>(r1[2 * x + 1])
            ) - avgBlack;
            dst[x] = std::max(0.0f, v);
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

static void bilateralToneMap(
    std::vector<float>& linearRgb,
    int w,
    int h,
    float shadowLift,
    float highlightCompress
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

static inline uint8_t linearToSrgb8(float v) {
    v = clampf(v, 0.0f, 1.0f);
    float s = (v <= 0.0031308f) ? (12.92f * v) : (1.055f * std::pow(v, 1.0f / 2.4f) - 0.055f);
    return static_cast<uint8_t>(std::lround(clampf(s * 255.0f, 0.0f, 255.0f)));
}

static void reduceChromaNoise(std::vector<float>& rgb, int w, int h, float iso) {
    // Edge-aware chroma-only smoothing. Three rolling rows keep memory bounded;
    // luminance is preserved, so fine edges and natural skin texture remain intact.
    const float strength = clampf((iso - 250.0f) / 2200.0f, 0.0f, 0.48f);
    if (strength < 0.02f || w < 3 || h < 3) return;
    struct ChromaRow {
        std::vector<float> y, cb, cr;
        explicit ChromaRow(int width) : y(width), cb(width), cr(width) {}
    };
    auto loadRow = [&](int row, ChromaRow& out) {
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
    ChromaRow prev(w), curr(w), next(w);
    loadRow(0, prev);
    loadRow(1, curr);
    loadRow(2, next);
    for (int y = 1; y < h - 1; ++y) {
        for (int x = 1; x < w - 1; ++x) {
            const float centerY = curr.y[x];
            float sumCb = 0.0f, sumCr = 0.0f, weightSum = 0.0f;
            for (int dy = -1; dy <= 1; ++dy) {
                const ChromaRow& row = dy < 0 ? prev : (dy > 0 ? next : curr);
                for (int dx = -1; dx <= 1; ++dx) {
                    const int xx = x + dx;
                    const float d = std::fabs(row.y[xx] - centerY);
                    const float spatial = (dx == 0 && dy == 0) ? 1.0f : ((dx == 0 || dy == 0) ? 0.72f : 0.5f);
                    const float weight = spatial * std::exp(-d * 10.0f);
                    sumCb += row.cb[xx] * weight;
                    sumCr += row.cr[xx] * weight;
                    weightSum += weight;
                }
            }
            const float avgCb = sumCb / std::max(1e-6f, weightSum);
            const float avgCr = sumCr / std::max(1e-6f, weightSum);
            const float cb = curr.cb[x] * (1.0f - strength) + avgCb * strength;
            const float cr = curr.cr[x] * (1.0f - strength) + avgCr * strength;
            const float r = centerY + cr / 0.6350f;
            const float b = centerY + cb / 0.5389f;
            const float g = (centerY - 0.2126f * r - 0.0722f * b) / 0.7152f;
            const size_t i = (static_cast<size_t>(y) * w + x) * 3;
            rgb[i] = std::max(0.0f, r);
            rgb[i + 1] = std::max(0.0f, g);
            rgb[i + 2] = std::max(0.0f, b);
        }
        if (y + 2 < h) {
            prev.y.swap(curr.y); prev.cb.swap(curr.cb); prev.cr.swap(curr.cr);
            curr.y.swap(next.y); curr.cb.swap(next.cb); curr.cr.swap(next.cr);
            loadRow(y + 2, next);
        }
    }
}

static std::vector<uint8_t> developBayerToSrgb(
    const std::vector<uint16_t>& bayer,
    const FrameMeta& meta,
    float shadowLift,
    float highlightCompress
) {
    const int w = meta.width;
    const int h = meta.height;
    const float whiteSpan = std::max(1.0f, meta.whiteLevel - meta.blackLevel[0]);
    std::vector<float> linearRgb(static_cast<size_t>(w) * h * 3, 0.0f);

    auto samp = [&](int x, int y) -> float {
        x = std::clamp(x, 0, w - 1);
        y = std::clamp(y, 0, h - 1);
        int ch = cfaChannel(x, y, meta.cfaPattern);
        float raw = static_cast<float>(bayer[static_cast<size_t>(y) * w + x]);
        return std::max(0.0f, (raw - meta.blackLevel[ch]) / whiteSpan) * meta.wbGains[ch];
    };

    const unsigned int numThreads = std::max(1u, std::min(8u, std::thread::hardware_concurrency()));
    std::vector<std::thread> workers;
    workers.reserve(numThreads);

    auto worker = [&](int yStart, int yEnd) {
        for (int y = yStart; y < yEnd; ++y) {
            for (int x = 0; x < w; ++x) {
                int ch = cfaChannel(x, y, meta.cfaPattern);
                float r = 0.0f, g = 0.0f, b = 0.0f;
                if (ch == 0) {
                    r = samp(x, y);
                    g = 0.25f * (samp(x - 1, y) + samp(x + 1, y) + samp(x, y - 1) + samp(x, y + 1));
                    b = 0.25f * (samp(x - 1, y - 1) + samp(x + 1, y - 1) + samp(x - 1, y + 1) + samp(x + 1, y + 1));
                } else if (ch == 3) {
                    b = samp(x, y);
                    g = 0.25f * (samp(x - 1, y) + samp(x + 1, y) + samp(x, y - 1) + samp(x, y + 1));
                    r = 0.25f * (samp(x - 1, y - 1) + samp(x + 1, y - 1) + samp(x - 1, y + 1) + samp(x + 1, y + 1));
                } else {
                    int leftCh = cfaChannel(std::max(0, x - 1), y, meta.cfaPattern);
                    g = samp(x, y);
                    if (leftCh == 0) {
                        r = 0.5f * (samp(x - 1, y) + samp(x + 1, y));
                        b = 0.5f * (samp(x, y - 1) + samp(x, y + 1));
                    } else {
                        b = 0.5f * (samp(x - 1, y) + samp(x + 1, y));
                        r = 0.5f * (samp(x, y - 1) + samp(x, y + 1));
                    }
                }

                float cr = meta.ccm[0] * r + meta.ccm[1] * g + meta.ccm[2] * b;
                float cg = meta.ccm[3] * r + meta.ccm[4] * g + meta.ccm[5] * b;
                float cb = meta.ccm[6] * r + meta.ccm[7] * g + meta.ccm[8] * b;

                size_t i = (static_cast<size_t>(y) * w + x) * 3;
                linearRgb[i]     = std::max(0.0f, cr);
                linearRgb[i + 1] = std::max(0.0f, cg);
                linearRgb[i + 2] = std::max(0.0f, cb);
            }
        }
    };

    int rowsPer = (h + static_cast<int>(numThreads) - 1) / static_cast<int>(numThreads);
    for (unsigned int t = 0; t < numThreads; ++t) {
        int ys = static_cast<int>(t) * rowsPer;
        int ye = std::min(h, ys + rowsPer);
        if (ys < ye) workers.emplace_back(worker, ys, ye);
    }
    for (auto& th : workers) th.join();

    reduceChromaNoise(linearRgb, w, h, meta.iso);
    bilateralToneMap(linearRgb, w, h, shadowLift, highlightCompress);

    std::vector<uint8_t> out(static_cast<size_t>(w) * h * 3);
    for (size_t i = 0; i < out.size(); ++i) {
        out[i] = linearToSrgb8(linearRgb[i]);
    }
    return out;
}

} // namespace

double computeRawSharpness(
    const uint16_t* raw,
    int width,
    int height,
    int rowStridePixels
) {
    int x0 = (width / 4) & ~1;
    int y0 = (height / 4) & ~1;
    int x1 = (3 * width / 4) & ~1;
    int y1 = (3 * height / 4) & ~1;

    double sum = 0.0, sumSq = 0.0;
    int64_t count = 0;

    auto quad = [&](int x, int y) -> double {
        return 0.25 * (
            static_cast<double>(raw[static_cast<size_t>(y) * rowStridePixels + x]) +
            static_cast<double>(raw[static_cast<size_t>(y) * rowStridePixels + x + 1]) +
            static_cast<double>(raw[static_cast<size_t>(y + 1) * rowStridePixels + x]) +
            static_cast<double>(raw[static_cast<size_t>(y + 1) * rowStridePixels + x + 1])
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

HdrMergeResult mergeHdrPlusBurst(
    const std::vector<const uint16_t*>& frames,
    const std::vector<int>& rowStridesPixels,
    const FrameMeta& meta,
    bool developRgb,
    float shadowLiftStrength,
    float highlightCompress
) {
    HdrMergeResult result;
    const int n = static_cast<int>(frames.size());
    if (n <= 0) return result;

    const int w = meta.width;
    const int h = meta.height;
    result.mergedRaw.resize(static_cast<size_t>(w) * h);

    if (n == 1) {
        const int st = rowStridesPixels[0];
        for (int y = 0; y < h; ++y) {
            std::memcpy(result.mergedRaw.data() + static_cast<size_t>(y) * w,
                        frames[0] + static_cast<size_t>(y) * st,
                        static_cast<size_t>(w) * sizeof(uint16_t));
        }
        result.referenceIndex = 0;
        result.framesUsed = 1;
        if (developRgb) {
            result.developedRgb = developBayerToSrgb(result.mergedRaw, meta, shadowLiftStrength, highlightCompress);
        }
        return result;
    }

    int refIdx = 0;
    double bestSharp = -1.0;
    for (int i = 0; i < std::min(3, n); ++i) {
        double s = computeRawSharpness(frames[i], w, h, rowStridesPixels[i]);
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
        pyramids[i].push_back(downsampleBayerToGray(frames[i], w, h, rowStridesPixels[i], meta.blackLevel));
        for (int l = 1; l < pyrLevels; ++l) {
            pyramids[i].push_back(downsample2x(pyramids[i].back()));
        }
    }

    const size_t nPix = static_cast<size_t>(w) * h;
    std::vector<float> acc(nPix, 0.0f);
    std::vector<float> wAcc(nPix, 1.0f);
    const uint16_t* refPtr = frames[refIdx];
    const int refStride = rowStridesPixels[refIdx];
    for (int y = 0; y < h; ++y) {
        const uint16_t* srcRow = refPtr + static_cast<size_t>(y) * refStride;
        float* dstRow = acc.data() + static_cast<size_t>(y) * w;
        for (int x = 0; x < w; ++x) dstRow[x] = static_cast<float>(srcRow[x]);
    }

    const float isoGain = std::max(0.25f, meta.iso / 100.0f);
    const float shotCoeff = 0.008f * meta.whiteLevel * 0.002f * isoGain;
    const float readVar = (2.5f * isoGain) * (2.5f * isoGain);

    const int tileHalf = 16;
    const int tileFull = 32;
    double totalDisp = 0.0;
    int totalVecs = 0;
    int used = 1;

    for (int k = 0; k < n; ++k) {
        if (k == refIdx) continue;
        int tx = 0, ty = 0;
        std::vector<MotionVec> flow = alignPyramid(pyramids[refIdx], pyramids[k], tileHalf, tx, ty);
        const uint16_t* altPtr = frames[k];
        const int altStride = rowStridesPixels[k];

        for (int j = 0; j < ty; ++j) {
            int yStart = j * tileFull;
            int yEnd = std::min(h, yStart + tileFull);
            for (int i = 0; i < tx; ++i) {
                int xStart = i * tileFull;
                int xEnd = std::min(w, xStart + tileFull);
                MotionVec mv = flow[static_cast<size_t>(j) * tx + i];
                // Even shifts strictly preserve Bayer CFA parity (GRBG)
                int dx = mv.dx * 2;
                int dy = mv.dy * 2;
                totalDisp += std::hypot(static_cast<double>(dx), static_cast<double>(dy));
                ++totalVecs;

                double rmsSum = 0.0, diffSum = 0.0;
                int cnt = 0;
                for (int y = yStart; y < yEnd; y += 2) {
                    int ay = y + dy;
                    if (ay < 0 || ay >= h) continue;
                    const uint16_t* rRow = refPtr + static_cast<size_t>(y) * refStride;
                    const uint16_t* aRow = altPtr + static_cast<size_t>(ay) * altStride;
                    for (int x = xStart; x < xEnd; x += 2) {
                        int ax = x + dx;
                        if (ax < 0 || ax >= w) continue;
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
                float expectedVar = std::max(16.0f, shotCoeff * rms + readVar);
                float ratio = mse / (expectedVar * 3.5f);
                float tileWt = 1.0f / (1.0f + ratio * ratio);
                if (tileWt < 0.08f) continue;

                for (int y = yStart; y < yEnd; ++y) {
                    int ay = y + dy;
                    if (ay < 0 || ay >= h) continue;
                    const uint16_t* aRow = altPtr + static_cast<size_t>(ay) * altStride;
                    float* dstAcc = acc.data() + static_cast<size_t>(y) * w;
                    float* dstW = wAcc.data() + static_cast<size_t>(y) * w;
                    for (int x = xStart; x < xEnd; ++x) {
                        int ax = x + dx;
                        if (ax < 0 || ax >= w) continue;
                        dstAcc[x] += static_cast<float>(aRow[ax]) * tileWt;
                        dstW[x] += tileWt;
                    }
                }
            }
        }
        ++used;
    }

    const float maxVal = meta.whiteLevel;
    for (size_t i = 0; i < nPix; ++i) {
        result.mergedRaw[i] = static_cast<uint16_t>(std::lround(clampf(acc[i] / std::max(1.0f, wAcc[i]), 0.0f, maxVal)));
    }

    result.framesUsed = used;
    result.meanDisplacementPx = totalVecs > 0 ? static_cast<float>(totalDisp / totalVecs) : 0.0f;

    // Release alignment pyramids and float accumulators before allocating linear RGB buffers
    std::vector<std::vector<GrayPlane>>().swap(pyramids);
    std::vector<float>().swap(acc);
    std::vector<float>().swap(wAcc);

    if (developRgb) {
        result.developedRgb = developBayerToSrgb(result.mergedRaw, meta, shadowLiftStrength, highlightCompress);
    }
    return result;
}

} // namespace helioraw
