#include "long_exposure_stacker.h"

#include <algorithm>
#include <cmath>
#include <vector>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define HELIORAW_HAS_NEON 1
#else
#define HELIORAW_HAS_NEON 0
#endif

namespace helioraw {

LongExposureStacker::LongExposureStacker(int width, int height, StackMode mode, float whiteLevel)
    : mWidth(width),
      mHeight(height),
      mMode(mode),
      mWhiteLevel(whiteLevel),
      mAccum(static_cast<size_t>(width) * height, 0.0f) {}

void LongExposureStacker::setDarkFrame(
    const uint16_t* dark,
    int rowStridePixels,
    const float blackLevel[4]
) {
    // Store dark signal only; the sensor black pedestal is restored at finalize.
    const float avgBlack = 0.25f * (blackLevel[0] + blackLevel[1] + blackLevel[2] + blackLevel[3]);
    mDark.resize(static_cast<size_t>(mWidth) * mHeight);
    for (int y = 0; y < mHeight; ++y) {
        const uint16_t* src = dark + static_cast<size_t>(y) * rowStridePixels;
        float* dst = mDark.data() + static_cast<size_t>(y) * mWidth;
        for (int x = 0; x < mWidth; ++x) dst[x] = std::max(0.0f, static_cast<float>(src[x]) - avgBlack);
    }
    mHasDark = true;
}

void LongExposureStacker::accumulateFrame(
    const uint16_t* frame,
    int rowStridePixels,
    const float blackLevel[4]
) {
    const float avgBlack = 0.25f * (blackLevel[0] + blackLevel[1] + blackLevel[2] + blackLevel[3]);
    for (int y = 0; y < mHeight; ++y) {
        const uint16_t* src = frame + static_cast<size_t>(y) * rowStridePixels;
        float* dst = mAccum.data() + static_cast<size_t>(y) * mWidth;
        const float* drk = mHasDark ? (mDark.data() + static_cast<size_t>(y) * mWidth) : nullptr;

        int x = 0;
#if HELIORAW_HAS_NEON
        float32x4_t vBlack = vdupq_n_f32(avgBlack);
        float32x4_t vZero = vdupq_n_f32(0.0f);
        for (; x + 4 <= mWidth; x += 4) {
            uint16x4_t p16 = vld1_u16(src + x);
            float32x4_t val = vcvtq_f32_u32(vmovl_u16(p16));
            if (drk) {
                val = vmaxq_f32(vsubq_f32(val, vld1q_f32(drk + x)), vZero);
            } else {
                val = vmaxq_f32(vsubq_f32(val, vBlack), vZero);
            }
            float32x4_t acc = vld1q_f32(dst + x);
            acc = (mMode == StackMode::MEAN) ? vaddq_f32(acc, val) : vmaxq_f32(acc, val);
            vst1q_f32(dst + x, acc);
        }
#endif
        for (; x < mWidth; ++x) {
            float sub = drk ? drk[x] : avgBlack;
            float val = std::max(0.0f, static_cast<float>(src[x]) - sub);
            if (mMode == StackMode::MEAN) dst[x] += val;
            else dst[x] = std::max(dst[x], val);
        }
    }
    ++mFrameCount;
}

void LongExposureStacker::finalize(
    uint16_t* outBayer,
    const float blackLevel[4],
    bool suppressHotPixels
) const {
    const float invN = (mMode == StackMode::MEAN && mFrameCount > 0)
        ? (1.0f / static_cast<float>(mFrameCount))
        : 1.0f;
    const float avgBlack = 0.25f * (blackLevel[0] + blackLevel[1] + blackLevel[2] + blackLevel[3]);
    const size_t n = static_cast<size_t>(mWidth) * mHeight;

    for (size_t i = 0; i < n; ++i) {
        outBayer[i] = static_cast<uint16_t>(std::lround(std::clamp(mAccum[i] * invN + avgBlack, 0.0f, mWhiteLevel)));
    }

    if (suppressHotPixels && mWidth > 4 && mHeight > 4) {
        std::vector<uint16_t> copy(outBayer, outBayer + n);
        const uint16_t thresh = static_cast<uint16_t>(mWhiteLevel * 0.12f);
        for (int y = 2; y < mHeight - 2; ++y) {
            for (int x = 2; x < mWidth - 2; ++x) {
                uint16_t c = copy[static_cast<size_t>(y) * mWidth + x];
                uint16_t n0 = copy[static_cast<size_t>(y - 2) * mWidth + x];
                uint16_t n1 = copy[static_cast<size_t>(y + 2) * mWidth + x];
                uint16_t n2 = copy[static_cast<size_t>(y) * mWidth + (x - 2)];
                uint16_t n3 = copy[static_cast<size_t>(y) * mWidth + (x + 2)];
                uint16_t maxNb = std::max(std::max(n0, n1), std::max(n2, n3));
                uint16_t avgNb = static_cast<uint16_t>((n0 + n1 + n2 + n3) / 4);
                if (c > maxNb + thresh && c > avgNb * 2) {
                    outBayer[static_cast<size_t>(y) * mWidth + x] = avgNb;
                }
            }
        }
    }
}

void LongExposureStacker::buildPreview(
    uint8_t* outRgba,
    int previewW,
    int previewH,
    const float /*blackLevel*/[4]
) const {
    const float invN = (mMode == StackMode::MEAN && mFrameCount > 0)
        ? (1.0f / static_cast<float>(mFrameCount))
        : 1.0f;
    const float norm = 1.0f / std::max(1.0f, mWhiteLevel);

    for (int py = 0; py < previewH; ++py) {
        int sy = std::min(mHeight - 2, (py * mHeight) / previewH) & ~1;
        for (int px = 0; px < previewW; ++px) {
            int sx = std::min(mWidth - 2, (px * mWidth) / previewW) & ~1;
            float v = 0.25f * (
                mAccum[static_cast<size_t>(sy) * mWidth + sx] +
                mAccum[static_cast<size_t>(sy) * mWidth + sx + 1] +
                mAccum[static_cast<size_t>(sy + 1) * mWidth + sx] +
                mAccum[static_cast<size_t>(sy + 1) * mWidth + sx + 1]
            ) * invN * norm;
            uint8_t g = static_cast<uint8_t>(std::lround(std::pow(std::clamp(v * 2.0f, 0.0f, 1.0f), 1.0f / 2.2f) * 255.0f));
            size_t o = (static_cast<size_t>(py) * previewW + px) * 4;
            outRgba[o] = g;
            outRgba[o + 1] = g;
            outRgba[o + 2] = g;
            outRgba[o + 3] = 255;
        }
    }
}

} // namespace helioraw
