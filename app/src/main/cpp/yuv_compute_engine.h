#pragma once

#include <cstdint>
#include <vector>

namespace helioraw {

struct YuvFrameView {
    const uint8_t* y = nullptr;
    const uint8_t* u = nullptr;
    const uint8_t* v = nullptr;
};

struct YuvHdrResult {
    std::vector<uint8_t> rgb; // width * height * 3 sRGB uint8
    int referenceIndex = 0;
    int framesUsed = 0;
    float meanDisplacementPx = 0.0f;
};

void convertYuv420ToSrgb(
    const YuvFrameView& frame,
    int width,
    int height,
    uint8_t* outRgb
);

YuvHdrResult mergeHdrPlusYuvBurst(
    const std::vector<YuvFrameView>& frames,
    int width,
    int height,
    float iso,
    float shadowLiftStrength,
    float highlightCompress,
    float chromaNoiseScale = 1.0f
);

class LongExposureYuvStacker {
public:
    LongExposureYuvStacker(int width, int height, int mode);

    void accumulateFrame(const YuvFrameView& frame);
    int frameCount() const { return mFrameCount; }
    void finalize(uint8_t* outRgb, bool suppressHotPixels) const;
    void buildPreview(uint8_t* outRgba, int previewW, int previewH) const;

private:
    int mWidth;
    int mHeight;
    int mMode; // 0 = MEAN, 1 = LIGHTEN (TRAILS)
    int mFrameCount = 0;
    std::vector<float> mAccumLinearRgb; // w * h * 3 linear float
};

} // namespace helioraw
