package com.helioraw.camera.gl

/**
 * OpenGL ES 3.20 shaders running on Mali-G57 MC2 (driver r54p1+).
 * Clean recording pass: optional float-precision HelioLog shaping + sub-LSB TPDF dither,
 * zero artificial edge sharpening!
 * Preview pass supports optional horizontal mirroring for selfie camera without flipping encoded video.
 */
object CameraShaders {

    val VERTEX_SHADER = """
        #version 320 es
        layout(location = 0) in vec4 aPosition;
        layout(location = 1) in vec2 aTexCoord;
        uniform mat4 uTexMatrix;
        out vec2 vTexCoord;
        void main() {
            // Keep the display quad axis-aligned. Camera orientation belongs
            // in texture sampling, not clip-space geometry: the EGL surface is
            // rectangular, so rotating this quad distorts its aspect ratio.
            gl_Position = aPosition;
            vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    val FRAGMENT_SHADER = """
        #version 320 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;

        in vec2 vTexCoord;
        out vec4 fragColor;

        uniform samplerExternalOES uCameraTex;
        uniform vec2 uTexelSize;
        uniform int uIsPreviewPass;      // 1 = display HUD overlays allowed, 0 = clean encode output
        uniform int uApplyLogInShader;   // 1 = apply float-precision HelioLog curve
        uniform int uApplyRec709Lut;     // 1 = display-only Rec.709 viewing LUT
        uniform int uShowZebra;          // 1 = highlight clipping stripes (>95%)
        uniform int uShowPeaking;        // 1 = Sobel focus peaking on preview only
        uniform int uApplyDither;        // 1 = +/- 0.5 LSB TPDF dither before encode
        uniform float uTimeSeed;
        uniform float uPreviewRotation;
        uniform int uMirrorPreviewX;
        uniform float uSourceAspect;
        uniform float uTargetAspect;
        uniform vec2 uViewportSize;
        uniform int uShowGrid;

        float luma(vec3 c) {
            return dot(c, vec3(0.2126, 0.7152, 0.0722));
        }

        vec3 applyHelioLog(vec3 linearC) {
            vec3 c = max(linearC, vec3(0.0));
            vec3 low = 0.07 + c * 4.5;
            vec3 high = 0.072 + 0.24719 * log(5.555556 * c + 0.052);
            return clamp(mix(low, high, step(vec3(0.01), c)), 0.0, 1.0);
        }

        vec3 viewLutRec709(vec3 logC) {
            vec3 c = clamp((logC - 0.07) / 0.88, 0.0, 1.0);
            vec3 s = c * c * (3.0 - 2.0 * c);
            return clamp(pow(s, vec3(1.0 / 1.15)), 0.0, 1.0);
        }

        float hash12(vec2 p) {
            vec3 p3 = fract(vec3(p.xyx) * 0.1031);
            p3 += dot(p3, p3.yzx + 33.33);
            return fract((p3.x + p3.y) * p3.z);
        }

        void main() {
            vec2 uv = vTexCoord;
            float sourceAspect = max(uSourceAspect, 0.001);
            float targetAspect = max(uTargetAspect, 0.001);

            if (uIsPreviewPass == 1) {
                // Fit the correctly oriented image into the portrait viewport
                // before rotating its sample coordinates. This preserves the
                // full frame without stretching or rotating the letterbox.
                if (sourceAspect > targetAspect) {
                    float imageHeight = targetAspect / sourceAspect;
                    float top = (1.0 - imageHeight) * 0.5;
                    if (uv.y < top || uv.y > top + imageHeight) {
                        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                        return;
                    }
                    uv.y = (uv.y - top) / imageHeight;
                } else {
                    float imageWidth = sourceAspect / targetAspect;
                    float left = (1.0 - imageWidth) * 0.5;
                    if (uv.x < left || uv.x > left + imageWidth) {
                        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                        return;
                    }
                    uv.x = (uv.x - left) / imageWidth;
                }

                // Convert display-space coordinates to camera-buffer coordinates.
                // Use exact quarter-turn mappings, not a normalized square rotation:
                // rotating a non-square image with sin/cos around its center crops
                // source pixels because the x/y axes have different physical scales.
                // The letterbox has already been removed above, so each mapping
                // spans the complete camera buffer without stretching or cropping.
                float rotation = mod(uPreviewRotation + 360.0, 360.0);
                if (rotation > 45.0 && rotation < 135.0) {
                    uv = vec2(uv.y, 1.0 - uv.x);
                } else if (rotation >= 135.0 && rotation < 225.0) {
                    uv = vec2(1.0 - uv.x, 1.0 - uv.y);
                } else if (rotation >= 225.0 && rotation < 315.0) {
                    uv = vec2(1.0 - uv.y, uv.x);
                }
                // Selfie mirroring is applied in display space before the
                // orientation mapping, matching the preview's visual coordinates.
                if (uMirrorPreviewX == 1) {
                    // Mirror the displayed image, not the unrotated sensor axes.
                    if (rotation > 45.0 && rotation < 135.0) {
                        uv.y = 1.0 - uv.y;
                    } else if (rotation >= 225.0 && rotation < 315.0) {
                        uv.y = 1.0 - uv.y;
                    } else {
                        uv.x = 1.0 - uv.x;
                    }
                }
            } else {
                // Keep the encoder's existing fill/crop behavior independent
                // from the display-only letterboxing.
                if (sourceAspect > targetAspect) {
                    uv.x = (uv.x - 0.5) * (targetAspect / sourceAspect) + 0.5;
                } else {
                    uv.y = (uv.y - 0.5) * (sourceAspect / targetAspect) + 0.5;
                }
            }

            vec3 col = texture(uCameraTex, uv).rgb;

            if (uApplyLogInShader == 1) {
                col = applyHelioLog(max(col, vec3(0.0)));
            }

            if (uIsPreviewPass == 0) {
                // CLEAN ENCODE OUTPUT: zero overlays, zero sharpening, un-mirrored!
                if (uApplyDither == 1) {
                    float r1 = hash12(gl_FragCoord.xy + uTimeSeed);
                    float r2 = hash12(gl_FragCoord.xy * 1.37 + uTimeSeed * 2.1);
                    float tpdf = (r1 + r2 - 1.0) / 255.0;
                    col = clamp(col + vec3(tpdf), 0.0, 1.0);
                }
                fragColor = vec4(col, 1.0);
                return;
            }

            // PREVIEW MONITORING PASS
            vec3 disp = (uApplyRec709Lut == 1) ? viewLutRec709(col) : col;

            if (uShowZebra == 1) {
                float y = luma(col);
                if (y > 0.95) {
                    float stripe = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) * 0.08));
                    disp = mix(disp, vec3(1.0, 0.25, 0.2), stripe * 0.55);
                }
            }

            if (uShowPeaking == 1) {
                float cx = luma(texture(uCameraTex, uv + vec2(uTexelSize.x, 0.0)).rgb)
                         - luma(texture(uCameraTex, uv - vec2(uTexelSize.x, 0.0)).rgb);
                float cy = luma(texture(uCameraTex, uv + vec2(0.0, uTexelSize.y)).rgb)
                         - luma(texture(uCameraTex, uv - vec2(0.0, uTexelSize.y)).rgb);
                float edge = length(vec2(cx, cy));
                if (edge > 0.16) {
                    disp = mix(disp, vec3(1.0, 0.82, 0.2), 0.8);
                }
            }

            if (uShowGrid == 1) {
                float gx = min(abs(gl_FragCoord.x - uViewportSize.x / 3.0), abs(gl_FragCoord.x - 2.0 * uViewportSize.x / 3.0));
                float gy = min(abs(gl_FragCoord.y - uViewportSize.y / 3.0), abs(gl_FragCoord.y - 2.0 * uViewportSize.y / 3.0));
                float gridLine = max(1.0 - smoothstep(0.7, 1.6, gx), 1.0 - smoothstep(0.7, 1.6, gy));
                disp = mix(disp, vec3(0.94, 0.97, 1.0), gridLine * 0.42);
            }
            fragColor = vec4(disp, 1.0);
        }
    """.trimIndent()
}
