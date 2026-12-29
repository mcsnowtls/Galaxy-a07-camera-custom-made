#pragma once

#include <cstdint>
#include <vector>

namespace helioraw {

enum class StackMode : int {
    MEAN = 0,
    LIGHTEN = 1
};

class LongExposureStacker {
public:
    LongExposureStacker(int width, int height, StackMode mode, float whiteLevel);

    void setDarkFrame(const uint16_t* dark, int rowStridePixels, const float blackLevel[4]);
    void accumulateFrame(const uint16_t* frame, int rowStridePixels, const float blackLevel[4]);
    int frameCount() const { return mFrameCount; }
    void finalize(uint16_t* outBayer, const float blackLevel[4], bool suppressHotPixels) const;
    void buildPreview(uint8_t* outRgba, int previewW, int previewH, const float blackLevel[4]) const;

private:
    int mWidth;
    int mHeight;
    StackMode mMode;
    float mWhiteLevel;
    int mFrameCount = 0;
    bool mHasDark = false;
    std::vector<float> mAccum;
    std::vector<float> mDark;
};

} // namespace helioraw
