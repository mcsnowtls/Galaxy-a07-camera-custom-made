#pragma once

#include <cstdint>
#include <vector>

namespace helioraw {

struct FrameMeta {
    int width;
    int height;
    int rowStrideBytes;
    int cfaPattern;       // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
    float blackLevel[4];  // Per-channel Bayer black level
    float whiteLevel;
    float wbGains[4];     // [R, G_even, G_odd, B]
    float ccm[9];         // 3x3 sensor-to-sRGB matrix (row-major)
    float iso;
    int64_t exposureNs;
};

struct HdrMergeResult {
    std::vector<uint16_t> mergedRaw;   // width * height linear Bayer uint16
    std::vector<uint8_t> developedRgb; // Optional width * height * 3 sRGB uint8
    int referenceIndex = 0;
    int framesUsed = 0;
    float meanDisplacementPx = 0.0f;
};

double computeRawSharpness(
    const uint16_t* raw,
    int width,
    int height,
    int rowStridePixels
);

HdrMergeResult mergeHdrPlusBurst(
    const std::vector<const uint16_t*>& frames,
    const std::vector<int>& rowStridesPixels,
    const FrameMeta& meta,
    bool developRgb,
    float shadowLiftStrength,
    float highlightCompress
);

} // namespace helioraw
