package com.haooz.softglass.glass

import com.haooz.softglass.shape.G2CapsuleField
import com.haooz.softglass.shape.G2CornerField
import com.haooz.softglass.shape.G2SdfCommon

/**
 * 玻璃光学的几何基座：与裁剪 Path 同一套 G2 角部场。
 *
 * 轮廓、倒角带宽度、法线与液态折射位移均读此场。
 * 角部以外取直边解析解，角部方框内求解贝塞尔最近点。
 */
internal val GLASS_SDF = """
uniform float2 uExt;
uniform float4 uBezA;
uniform float4 uBezB;
uniform float4 uEnds;
uniform float4 uArc;
uniform float uCapsule;
uniform float uCapEdge;
uniform float4 uCapBez;
uniform float2 uCapA;
uniform float uCapR;
uniform float uCapAxis;
""" + G2SdfCommon.HELPERS_GLSL + G2CornerField.SDF_GLSL + G2CapsuleField.SDF_GLSL + """
/**
 * 世界坐标下的有符号距离（外正内负）与外法线。
 *
 * 角部局部系里两个轴都朝形状内部，所以在折回世界系时方向要按 `p` 的象限翻两次。
 * `reach` 之外的像素离角部至少这么远，直边解析解就是精确值。
 *
 * 半径吃掉短边一半时形状走胶囊拓扑：端头是「肩部贝塞尔 + 90° 圆弧 + 对称肩部」，
 * 单角场表达不了，改走 [G2CapsuleField] 的端头场（长轴竖直时把 x / y 换过来）。
 */
float glassSd(float2 p, float2 halfSize, float reach, out float2 nrm) {
    if (uCapsule > 0.5) {
        bool vert = uCapAxis > 0.5;
        float2 ps = vert ? p.yx : p;
        float2 hs = vert ? halfSize.yx : halfSize;
        // 折叠系：x 指向形状内部（越靠端头越负）、y 朝外为正
        float2 q = float2(hs.x - uCapR - abs(ps.x), abs(ps.y));
        float2 ln;
        float sd = capsuleEndSd(q, ln);
        // 两个轴相对 `p` 的朝向相反：x 是折反的（∂q.x/∂p.x = -sign），y 是折正的，
        // 所以 x 要翻、y 不翻。写反了端头整片背光，高光会跳到光源的对角。
        float2 n = float2(ps.x < 0.0 ? ln.x : -ln.x, ps.y < 0.0 ? -ln.y : ln.y);
        nrm = vert ? n.yx : n;
        return sd;
    }
    float2 ab = halfSize - abs(p);
    if (ab.x > uExt.x + reach) {
        nrm = float2(0.0, p.y < 0.0 ? -1.0 : 1.0);
        return -ab.y;
    }
    if (ab.y > uExt.y + reach) {
        nrm = float2(p.x < 0.0 ? -1.0 : 1.0, 0.0);
        return -ab.x;
    }
    float2 ln;
    float sd = g2CornerSd(ab, ln);
    nrm = float2(p.x < 0.0 ? ln.x : -ln.x, p.y < 0.0 ? ln.y : -ln.y);
    return sd;
}
"""

/**
 * 液态玻璃折射位移场：沿外法线向内采样，剖面 `1 - sqrt(1 - t²)`。
 *
 * 法线取自精确 G2 场，曲率连续，无需放宽梯度半径补偿。
 * 硬切位置 `uLiquidInnerX`（edgePow = 4 时约 0.564×edgeWidth）内折射带高须卡在其内，
 * 边光 / 反射须由 `liquidEdgeGate` 收到 0，以免内区边界出现折射硬边。
 */
internal val GLASS_LIQUID = """
uniform float uLiquid;
uniform float uLiquidHeightPx;
uniform float uLiquidAmountPx;
uniform float uLiquidDepth;
uniform float uLiquidDispersion;
uniform float uLiquidInnerX;

float liquidCircleMap(float t) {
    t = clamp(t, 0.0, 1.0);
    return 1.0 - sqrt(max(1.0 - t * t, 0.0));
}

// 柔光的 inner 是硬切：从 x ≈ uLiquidInnerX 起方向光与反射整段消失。
// 液态档把这两项在到达边界前收干净，否则折射带内侧会出现一条「折射突然消失」的直边。
float liquidEdgeGate(float x) {
    if (uLiquid <= 0.5) { return 1.0; }
    return 1.0 - smoothstep(uLiquidInnerX * 0.45, uLiquidInnerX, x);
}

// 位移为负 = 往形状内部采样：边缘的内容被「压」进来，形成凸透镜的挤压感。
float2 liquidRefractOffset(float2 p, float2 nrm, float sd) {
    float band = clamp(-sd / max(uLiquidHeightPx, 1e-3), 0.0, 1.0);
    float amount = -liquidCircleMap(1.0 - band) * uLiquidAmountPx;
    float2 radial = p / max(length(p), 1e-3);
    float2 dir = nrm + uLiquidDepth * radial;
    return amount * dir / max(length(dir), 1e-4);
}
"""

/** 大模糊底色固定取金字塔最粗一级，与当前模糊档位无关。 */
internal val GLASS_WALLPAPER_COARSE = """
const float3 GLASS_LUMA = float3(0.2126, 0.7152, 0.0722);

float3 sampleCoarse(float2 texPx) {
    return uWallpaperCoarse.eval(
        clamp(texPx * uLevelScaleCoarse, float2(0.5), uTexSizeCoarse - 0.5)
    ).rgb;
}
"""

/** 相邻两级按权重混合，实现级别间连续过渡。 */
internal val GLASS_WALLPAPER_LEVELS = """
float3 sampleLevel(float2 texPx) {
    float3 a = uWallpaperA.eval(clamp(texPx * uLevelScaleA, float2(0.5), uTexSizeA - 0.5)).rgb;
    if (uBlendT <= 0.0) { return a; }
    float3 b = uWallpaperB.eval(clamp(texPx * uLevelScaleB, float2(0.5), uTexSizeB - 0.5)).rgb;
    return mix(a, b, uBlendT);
}
"""

/** 先模糊后调色：gcr 与 glassColor 的输入都取自重模糊后的背景色。 */
internal val GLASS_COLOR_PROCESS = """
uniform float3 uDarkerColor;
uniform float uBodyDensity;

float glassLuma(float3 c) { return dot(c, GLASS_LUMA); }

float3 glassDarker(float3 c) {
    float k = mix(0.0, uDarker, smoothstep(uDarkerRange.x, uDarkerRange.y, glassLuma(c)));
    return mix(c, uDarkerColor, k);
}

float3 glassAdjust(float3 c, float sat, float bri) {
    float l = dot(c, float3(0.2125, 0.7153, 0.0721));
    return mix(float3(l), c, sat) + bri;
}

float4 processGlassColor(float3 refractCol, float3 bigCol) {
    float3 c = glassDarker(refractCol);
    float l = clamp(glassLuma(c), 0.0, 1.0);
    float lc = ((uLuminance.x * l + uLuminance.y) * l + uLuminance.z) * l + uLuminance.w;
    float curve = clamp(lc, 0.0, 1.0) / max(l, 0.01) * smoothstep(0.0, 0.1, l);
    c = c * mix(1.0, curve, uLuminanceAmount);
    c = glassAdjust(c, uSaturation, uBrightness);

    float3 b = glassDarker(bigCol);
    b = glassAdjust(b, uBgSat, uBgBri);
    b = mix(b, float3(1.0), uInnerWhite);

    float lumin = clamp(glassLuma(b), 0.0, 1.0);
    float tBurn = (uBurn <= 0.0) ? 1.0 : pow(lumin, uBurn);
    tBurn -= 0.5;
    // 玻璃体浓度：ratio 同时决定乘法压暗量（gcr）与内区混色量（im），
    // 1 = 参考实现的密度；越小越接近纯窗口。
    float ratio = 0.8 * mix(lumin, 1.0, 1.587 * tBurn * tBurn * tBurn + 0.5) * uBodyDensity;

    float3 gcr = mix(float3(1.0), b, ratio);
    float m = (gcr.r + gcr.g + gcr.b) / 3.0;
    float gmask = smoothstep(0.0, 0.4, length(b - float3(m)));
    gcr = mix(float3(m), gcr, gmask);
    gcr = mix(gcr, uGlassColor.rgb, uGlassColor.a);

    float im = uInnerMix * ratio;
    c = mix(c * gcr, gcr, im);
    return float4(clamp(c, float3(0.0), float3(1.0)), 1.0);
}
"""
