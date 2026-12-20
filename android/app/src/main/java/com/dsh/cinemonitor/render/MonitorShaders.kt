package com.dsh.cinemonitor.render

/**
 * GLSL ES 3.00 着色器源码（对齐 iPad 版 `CMMetalShaders.h` 的 MSL 1.2 运行时着色器）。
 *
 * 说明：`RenderModule.createRenderer()` 无 Context 参数，因此着色器以 Kotlin 字符串常量内嵌
 * （与 iPad 版把 MSL 内嵌在 `CMMetalShaders.h` 的方式一致），不依赖 res/raw / assets。
 *
 * 主渲染 Pass（单 Pass 融合，逐步骤对齐 `cm_fragment_main`，数学公式与阈值逐字照搬）：
 *   全屏四边形 uvTransform（旋转/镜像/翻转/zoom/pan/等比适配）
 *   → ① YUV→RGB Rec.709（limited / full；NV12 / NV21 / YUV420P / OES）
 *   → ② 3D LUT（sampler3D，半纹素对齐）
 *   → ③ Rec.709 luma
 *   → ④ IRE 伪色（覆盖斑马）
 *   → ⑤ 双阈值斑马纹（斜纹相位用左上原点坐标，与 Metal `in.position` 对齐；伪色开启时斑马被覆盖）
 *   → ⑥ 峰值对焦（8-tap Sobel：平面路径用原始 Y，OES 路径用 luma 近似）
 *   → ⑦ 画幅遮罩压暗
 *   → ⑧ 信号丢失 0.65 压暗 + 无帧待机彩条
 * 第二 Pass：辅助线叠层（三分线/中心十字/安全框/画幅框，顶点为像素坐标）。
 *
 * 性能优化（与 iOS 的差异）：iPad Metal 单程序含全部效果分支；Mali-G52 上实测「全分支单程序」
 * 在 800×600 视口达 ~10–14 ms/帧（寄存器压力 + 未走分支仍参与寄存器分配）。这里改为
 * **按当前启用的辅助项在编译期裁剪**（lut / falseColor / zebra / peaking 四个特性位），
 * 等价着色逻辑按需组合编译并缓存（[GlScene]），默认无辅助时只剩最简 YUV→RGB 路径。
 */
internal object MonitorShaders {

    const val MAIN_VERTEX: String = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aScreenUV;
uniform mat4 uUvTransform;
out vec2 vScreenUV;
out vec2 vVideoUV;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vScreenUV = aScreenUV;
    vec4 centered = vec4(aScreenUV - 0.5, 0.0, 1.0);
    vec4 transformed = uUvTransform * centered;
    vVideoUV = transformed.xy + 0.5;
}
"""

    const val GUIDE_VERTEX: String = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aPixelPos;
uniform vec2 uViewportSize;
void main() {
    vec2 ndc = vec2(aPixelPos.x / uViewportSize.x * 2.0 - 1.0,
                    1.0 - aPixelPos.y / uViewportSize.y * 2.0);
    gl_Position = vec4(ndc, 0.0, 1.0);
}
"""

    const val GUIDE_FRAGMENT: String = """#version 300 es
precision mediump float;
uniform vec4 uColor;
out vec4 fragColor;
void main() {
    fragColor = uColor;
}
"""

    private const val FLAG_CONSTS = """
const int FLAG_HAS_VIDEO = 1;
const int FLAG_FULL_RANGE = 2;
const int FLAG_LUT = 4;
const int FLAG_FALSE_COLOR = 8;
const int FLAG_ZEBRA_HIGH = 16;
const int FLAG_ZEBRA_MID = 32;
const int FLAG_PEAKING = 64;
const int FLAG_PEAKING_MONO = 128;
const int FLAG_SIGNAL_LOST = 256;

const int PIXEL_FORMAT_NV12_RG = 0;
const int PIXEL_FORMAT_PLANAR = 1;
const int PIXEL_FORMAT_NV21 = 3;
"""

    private const val YUV_HELPER = """
// Rec.709 YUV -> RGB（对齐 MSL cm_yuv_to_rgb，CMMetalShaders.h:145-158）
vec3 cm_yuv_to_rgb(float y, vec2 cbcr, bool fullRange) {
    float Y = fullRange ? y : (y - (16.0 / 255.0)) * (255.0 / 219.0);
    float Cb = cbcr.x - 0.5;
    float Cr = cbcr.y - 0.5;
    if (!fullRange) {
        Cb *= (255.0 / 224.0);
        Cr *= (255.0 / 224.0);
    }
    float r = Y + 1.5748 * Cr;
    float g = Y - 0.1873 * Cb - 0.4681 * Cr;
    float b = Y + 1.8556 * Cb;
    return clamp(vec3(r, g, b), 0.0, 1.0);
}
"""

    private const val STANDBY_HELPER = """
// 无视频帧时的 SMPTE 风格待机彩条（对齐 MSL cm_standby_pattern，使用 videoUV）
vec3 cm_standby_pattern(vec2 uv) {
    if (uv.y < 0.72) {
        int idx = int(clamp(floor(uv.x * 7.0), 0.0, 6.0));
        if (idx == 0) return vec3(0.28, 0.28, 0.28);
        if (idx == 1) return vec3(0.28, 0.28, 0.04);
        if (idx == 2) return vec3(0.04, 0.28, 0.28);
        if (idx == 3) return vec3(0.04, 0.28, 0.04);
        if (idx == 4) return vec3(0.28, 0.04, 0.28);
        if (idx == 5) return vec3(0.28, 0.04, 0.04);
        return vec3(0.04, 0.04, 0.28);
    } else if (uv.y < 0.80) {
        return vec3(0.07, 0.075, 0.085);
    } else {
        float stepVal = floor(uv.x * 8.0) / 8.0;
        return vec3(stepVal * 0.22);
    }
}
"""

    private const val FALSE_COLOR_HELPER = """
// ARRI / SmallHD style IRE False Color（对齐 MSL cm_false_color，阈值精确照搬）
vec3 cm_false_color(float luma) {
    if (luma < 0.025) return vec3(0.32, 0.00, 0.55);
    if (luma < 0.050) return vec3(0.00, 0.18, 0.85);
    if (luma < 0.140) return vec3(0.00, 0.55, 0.85);
    if (luma < 0.380) return vec3(luma * 0.85);
    if (luma < 0.440) return vec3(0.15, 0.78, 0.25);
    if (luma < 0.520) return vec3(luma * 0.90);
    if (luma < 0.580) return vec3(0.95, 0.55, 0.68);
    if (luma < 0.780) return vec3(luma * 0.95);
    if (luma < 0.920) return vec3(0.95, 0.85, 0.15);
    if (luma < 0.980) return vec3(0.98, 0.50, 0.08);
    return vec3(0.95, 0.10, 0.10);
}
"""

    /**
     * 按特性位组合生成片元着色器。
     * 数学与 `CMMetalShaders.h` 的 `cm_fragment_main` 逐分支一致；仅在禁用特性时省略对应代码块
     * （falseColor 与 zebra 同时启用时按 Metal 语义只保留 falseColor）。
     */
    fun fragmentSource(
        oes: Boolean,
        lut: Boolean,
        falseColor: Boolean,
        zebra: Boolean,
        peaking: Boolean,
    ): String {
        val useZebra = zebra && !falseColor
        val sb = StringBuilder(8192)
        sb.append("#version 300 es\n")
        if (oes) sb.append("#extension GL_OES_EGL_image_external_essl3 : require\n")
        sb.append("precision highp float;\n")
        if (lut) sb.append("precision highp sampler3D;\n")
        sb.append("in vec2 vScreenUV;\n")
        sb.append("in vec2 vVideoUV;\n")
        sb.append("out vec4 fragColor;\n\n")

        // ---- uniforms ----
        if (oes) {
            sb.append("uniform samplerExternalOES uOesTex;\n")
            sb.append("uniform mat4 uOesTransform;\n")
        } else {
            sb.append("uniform sampler2D uYTex;\n")
            sb.append("uniform sampler2D uCbCrTex;\n")
            sb.append("uniform sampler2D uUTex;\n")
            sb.append("uniform sampler2D uVTex;\n")
            sb.append("uniform int uPixelFormat;\n")
        }
        sb.append("uniform int uFlags;\n")
        sb.append("uniform float uFrameMatteOpacity;\n")
        sb.append("uniform float uTargetAspectRatio;\n")
        sb.append("uniform float uViewportAspectRatio;\n")
        // P2-2 混合/径向揭示（动效由渲染器每帧写入；关闭时先动画 mix→0 再撤销特性 flag）
        sb.append("uniform float uPeakingMix;\n")
        sb.append("uniform float uReveal;\n")
        sb.append("uniform float uFalseColorMix;\n")
        sb.append("uniform float uZebraMix;\n")
        if (lut) {
            sb.append("uniform sampler3D uLutTex;\n")
            sb.append("uniform float uLutSize;\n")
        }
        if (useZebra) {
            sb.append("uniform float uZebraHighThreshold;\n")
            sb.append("uniform float uZebraMidThreshold;\n")
            sb.append("uniform int uFrameCounter;\n")
            sb.append("uniform vec2 uViewportSize;\n")
        }
        if (peaking) {
            sb.append("uniform vec3 uPeakingColor;\n")
            sb.append("uniform float uPeakingThreshold;\n")
            sb.append("uniform vec2 uTexelSize;\n")
        }
        sb.append('\n')
        sb.append(FLAG_CONSTS)
        sb.append(YUV_HELPER)
        if (!oes) {
            // 平面/半平面采样：与 MSL 主着色器同口径（线性过滤 clamp_to_edge）
            sb.append(
                """
vec3 cm_sample_color(vec2 uv, out float rawY) {
    rawY = texture(uYTex, uv).r;
    vec2 cbcr;
    if (uPixelFormat == PIXEL_FORMAT_PLANAR) {
        cbcr = vec2(texture(uUTex, uv).r, texture(uVTex, uv).r);
    } else if (uPixelFormat == PIXEL_FORMAT_NV21) {
        cbcr = texture(uCbCrTex, uv).gr;
    } else {
        cbcr = texture(uCbCrTex, uv).rg;
    }
    return cm_yuv_to_rgb(rawY, cbcr, (uFlags & FLAG_FULL_RANGE) != 0);
}
"""
            )
        } else {
            sb.append(
                """
vec3 cm_sample_oes(vec2 uv) {
    vec2 oesUV = (uOesTransform * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy;
    return texture(uOesTex, oesUV).rgb;
}

vec3 cm_sample_color(vec2 uv, out float rawY) {
    vec3 rgb = cm_sample_oes(uv);
    rawY = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    return rgb;
}
"""
            )
            if (peaking) {
                sb.append(
                    """
float cm_luma_at(vec2 uv) {
    return dot(cm_sample_oes(uv), vec3(0.2126, 0.7152, 0.0722));
}
"""
                )
            }
        }
        sb.append(STANDBY_HELPER)
        if (falseColor) sb.append(FALSE_COLOR_HELPER)

        // ---- main ----
        sb.append("\nvoid main() {\n")
        sb.append("    vec2 uv = vVideoUV;\n")
        sb.append("    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {\n")
        sb.append("        fragColor = vec4(0.0, 0.0, 0.0, 1.0);\n")
        sb.append("        return;\n")
        sb.append("    }\n")
        sb.append("    vec3 rgb;\n")
        sb.append("    float rawY = 0.0;\n")
        sb.append("    bool hasVideo = (uFlags & FLAG_HAS_VIDEO) != 0;\n")
        sb.append("    if (hasVideo) {\n")
        sb.append("        rgb = cm_sample_color(uv, rawY);\n")
        sb.append("    } else {\n")
        sb.append("        rgb = cm_standby_pattern(uv);\n")
        if (peaking) sb.append("        rawY = dot(rgb, vec3(0.2126, 0.7152, 0.0722));\n")
        sb.append("    }\n")
        if (lut) {
            sb.append(
                """
    if ((uFlags & FLAG_LUT) != 0 && uLutSize > 1.0) {
        vec3 lutCoord = (clamp(rgb, 0.0, 1.0) * (uLutSize - 1.0) + 0.5) / uLutSize;
        rgb = texture(uLutTex, lutCoord).rgb;
    }
"""
            )
        }
        sb.append("    float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));\n")
        if (falseColor || useZebra || peaking) {
            // 中心径向揭示掩码（P2-2）：dist 归一化到四角 = 1；uReveal=0 时全 0，uReveal=1 时全覆盖
            sb.append(
                """
    float revealDist = length(vScreenUV - vec2(0.5)) / 0.70710678;
    float revealMask = clamp((uReveal * 1.35 - revealDist) * 10.0, 0.0, 1.0);
"""
            )
        }
        if (falseColor) {
            sb.append(
                """
    if ((uFlags & FLAG_FALSE_COLOR) != 0) {
        vec3 fcResult = cm_false_color(luma);
        rgb = mix(rgb, fcResult, uFalseColorMix * revealMask);
    }
"""
            )
        }
        if (useZebra) {
            sb.append(
                """
    {
        bool hitHigh = ((uFlags & FLAG_ZEBRA_HIGH) != 0) && (luma >= uZebraHighThreshold);
        bool hitMid = ((uFlags & FLAG_ZEBRA_MID) != 0) && (abs(luma - uZebraMidThreshold) <= 0.025);
        if (hitHigh || hitMid) {
            int coord = int(gl_FragCoord.x + (uViewportSize.y - gl_FragCoord.y)) + (uFrameCounter & 15);
            int stripe = coord & 15;
            if (stripe < 5) {
                vec3 stripeResult = hitHigh ? mix(rgb, vec3(0.04), 0.82) : mix(rgb, vec3(0.95, 0.85, 0.2), 0.65);
                rgb = mix(rgb, stripeResult, uZebraMix * revealMask);
            }
        }
    }
"""
            )
        }
        if (peaking) {
            if (!oes) {
                sb.append(
                    """
    if ((uFlags & FLAG_PEAKING) != 0 && hasVideo) {
        vec2 t = uTexelSize;
        float tl = texture(uYTex, uv + vec2(-t.x, -t.y)).r;
        float tm = texture(uYTex, uv + vec2( 0.0, -t.y)).r;
        float tr = texture(uYTex, uv + vec2( t.x, -t.y)).r;
        float ml = texture(uYTex, uv + vec2(-t.x,  0.0)).r;
        float mr = texture(uYTex, uv + vec2( t.x,  0.0)).r;
        float bl = texture(uYTex, uv + vec2(-t.x,  t.y)).r;
        float bm = texture(uYTex, uv + vec2( 0.0,  t.y)).r;
        float br = texture(uYTex, uv + vec2( t.x,  t.y)).r;
        float gx = -tl - 2.0 * ml - bl + tr + 2.0 * mr + br;
        float gy = -tl - 2.0 * tm - tr + bl + 2.0 * bm + br;
        float edge = abs(gx) + abs(gy);
        if ((uFlags & FLAG_PEAKING_MONO) != 0 && uPeakingMix > 0.01) {
            rgb = mix(rgb, vec3(luma * 0.42), uPeakingMix);
        }
        if (edge > uPeakingThreshold) {
            float strength = clamp((edge - uPeakingThreshold) * 3.0, 0.0, 1.0);
            rgb = mix(rgb, uPeakingColor, strength * uPeakingMix * revealMask);
        }
    }
"""
                )
            } else {
                sb.append(
                    """
    if ((uFlags & FLAG_PEAKING) != 0 && hasVideo) {
        vec2 t = uTexelSize;
        float tl = cm_luma_at(uv + vec2(-t.x, -t.y));
        float tm = cm_luma_at(uv + vec2( 0.0, -t.y));
        float tr = cm_luma_at(uv + vec2( t.x, -t.y));
        float ml = cm_luma_at(uv + vec2(-t.x,  0.0));
        float mr = cm_luma_at(uv + vec2( t.x,  0.0));
        float bl = cm_luma_at(uv + vec2(-t.x,  t.y));
        float bm = cm_luma_at(uv + vec2( 0.0,  t.y));
        float br = cm_luma_at(uv + vec2( t.x,  t.y));
        float gx = -tl - 2.0 * ml - bl + tr + 2.0 * mr + br;
        float gy = -tl - 2.0 * tm - tr + bl + 2.0 * bm + br;
        float edge = abs(gx) + abs(gy);
        if ((uFlags & FLAG_PEAKING_MONO) != 0 && uPeakingMix > 0.01) {
            rgb = mix(rgb, vec3(luma * 0.42), uPeakingMix);
        }
        if (edge > uPeakingThreshold) {
            float strength = clamp((edge - uPeakingThreshold) * 3.0, 0.0, 1.0);
            rgb = mix(rgb, uPeakingColor, strength * uPeakingMix * revealMask);
        }
    }
"""
                )
            }
        }
        sb.append(
            """
    if (uTargetAspectRatio > 0.01 && uFrameMatteOpacity > 0.01) {
        bool outside = false;
        if (uTargetAspectRatio > uViewportAspectRatio) {
            float visibleH = uViewportAspectRatio / uTargetAspectRatio;
            float marginY = (1.0 - visibleH) * 0.5;
            outside = (vScreenUV.y < marginY || vScreenUV.y > (1.0 - marginY));
        } else {
            float visibleW = uTargetAspectRatio / uViewportAspectRatio;
            float marginX = (1.0 - visibleW) * 0.5;
            outside = (vScreenUV.x < marginX || vScreenUV.x > (1.0 - marginX));
        }
        if (outside) {
            rgb *= (1.0 - uFrameMatteOpacity);
        }
    }
    if ((uFlags & FLAG_SIGNAL_LOST) != 0) {
        rgb *= 0.65;
    }
    fragColor = vec4(rgb, 1.0);
}
"""
        )
        return sb.toString()
    }
}
