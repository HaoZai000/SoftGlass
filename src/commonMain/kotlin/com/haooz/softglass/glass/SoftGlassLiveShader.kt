package com.haooz.softglass.glass

/** 实时录制路径的 shader：采样控件脚下的真实内容。 */
val SOFT_GLASS_LIVE_SHADER = GLASS_SDF + GLASS_LIQUID + """
uniform shader content;

uniform float4 uShapeRect;

uniform float  uEdgePx;
uniform float  uEdgePow;
uniform float  uInvEdgePow;
uniform float  uThicknessPx;
uniform float  uReflectOffsetPx;
uniform float  uIOR;
uniform float  uReflStrength;
uniform float  uReflLighten;
uniform float  uColorPow;
uniform float4 uGlassColor;
uniform float  uAlpha;
uniform float  uInnerBottom;
uniform float  uEdgeHighlight;
uniform float  uLightFalloff;
uniform float3 uLightDir;
uniform float  uAngleK;
uniform float  uLightIntensity;
uniform float  uLightOpposite;
uniform float  uNmlZAAThreshold;

uniform float  uDarker;
uniform float2 uDarkerRange;
uniform float4 uLuminance;
uniform float  uLuminanceAmount;
uniform float  uSaturation;
uniform float  uBrightness;
uniform float  uBgSat;
uniform float  uBgBri;
uniform float  uInnerWhite;
uniform float  uInnerMix;
uniform float  uBurn;
uniform float  uUnshade;
uniform float  uUsePowGate;

const float3 GLASS_LUMA = float3(0.2126, 0.7152, 0.0722);

float luma(float3 c) { return dot(c, GLASS_LUMA); }

// 采样落在面板矩形内。采样层为了模糊向外多铺了一圈，那一圈只服务模糊；
// 折射 / 反射若取到它，边缘会吸到面板外侧的内容，出现一条暗带。
float4 sampleContentRGBA(float2 p) {
    float4 s = content.eval(clamp(p, uShapeRect.xy + 0.5, uShapeRect.zw - 0.5));
    return float4(s.rgb / max(s.a, 1e-4), s.a);
}

// 面板滑出屏幕时，采样层里对应那块是空的（透明）。空内容的 rgb 是 0，除以 alpha 得到纯黑，
// 拿去当颜色就会在卡片边缘画出一条黑带。取色先退到 anchor 这个像素：它脚下有内容，
// 覆盖度才不会是 0；退不回来就说明这个像素本来就没内容，交给覆盖度收掉。
float4 sampleColorRGBA(float2 p, float2 anchor) {
    float4 s = sampleContentRGBA(p);
    if (s.a < 0.02) {
        s = sampleContentRGBA(mix(p, anchor, 0.5));
        if (s.a < 0.02) { s = sampleContentRGBA(anchor); }
    }
    return s;
}

float3 sampleContent(float2 p, float2 anchor) {
    return sampleColorRGBA(p, anchor).rgb;
}

float3 contentBig(float2 p, float3 center) {
    float2 shapeSize = max(uShapeRect.zw - uShapeRect.xy, float2(1.0));
    float r = min(shapeSize.x, shapeSize.y) * 0.42;
    float3 sum = center;
    for (int i = 0; i < 2; i++) {
        float a = float(i) * 3.1415927 + 0.6;
        sum += sampleContent(p + float2(cos(a), sin(a)) * r, p);
    }
    return sum / 3.0;
}

float smooth5Map(float t) {
    t = mix(0.5, 1.0, t);
    t = clamp(t, 0.0, 1.0);
    t = t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
    return (t - 0.5) * 2.0;
}

float2 circleAt(float x) {
    float s = sqrt(clamp(x, 0.0, 1.0));
    float sr = max(s, 1e-2);
    float u = 0.5 + 0.5 * sr;
    return float2(smooth5Map(s), 15.0 * u * u * (1.0 - u) * (1.0 - u) / sr);
}

float3 miRefract(float3 I, float3 N, float eta) {
    float d = dot(N, I);
    float k = 1.0 - eta * eta * (1.0 - d * d);
    if (k < 0.0) { return float3(0.0); }
    return eta * I - (eta * d + sqrt(k)) * N;
}

float4 hsvv(float4 col, float lighten) {
    float v = luma(col.rgb);
    float w = smoothstep(0.0, 0.5, v);
    float k = mix(1.0 - v, v, w);
    float g = 1.0 + smoothstep(0.0, 1.0, lighten) * mix(0.75, 0.4, w);
    return float4((col.rgb + k) * g - k, col.a);
}

float dynamicAdd(float3 color) {
    return mix(0.5, mix(0.5, 1.0, smoothstep(0.2, 1.0, distance(float3(1.0), color))), luma(color));
}

float3 addLight(float3 color, float3 lightColor, float strength) {
    float w = 0.3 + 0.7 * clamp(1.9 - 2.15 * luma(color), 0.0, 1.0);
    return color + lightColor * strength * w;
}

float calculateLighting(float3 normal, float3 lightDir, float intensity) {
    float d = dot(normal, lightDir);
    float angleFactor = clamp(1.0 - sqrt(max(1.0 - d, 0.0)) * uAngleK, 0.0, 1.0);
    return max(d, 0.0) * intensity * angleFactor;
}

float4 processLighting(float4 color, float3 normal, float x, float falloffEnd) {
    float3 lightNormal = float3(normal.x, -normal.y, normal.z);
    float l1 = calculateLighting(lightNormal, uLightDir, uLightIntensity);
    float l2 = calculateLighting(lightNormal, uLightDir * float3(-1.0, -1.0, 1.0), uLightOpposite);
    float mask = (falloffEnd >= 0.999)
        ? 1.0
        : 1.0 - smoothstep(0.0, max(falloffEnd, 1e-3), x);
    float lightenParam = (l1 + l2) * 2.0 * dynamicAdd(color.rgb) * mask;
    return hsvv(color, lightenParam);
}

// 液态折射：直接在屏幕 px 里位移采样脚下内容；色散权重与参考实现逐项一致。
float3 sampleLiquidContent(float2 baseCoord, float2 p, float2 halfSize, float2 nrm, float sd) {
    float2 offset = liquidRefractOffset(p, nrm, sd);
    float2 base = baseCoord + offset;
    if (uLiquidDispersion <= 0.0) { return sampleContent(base, baseCoord); }

    float2 spread = offset * (uLiquidDispersion * (p.x * p.y) / max(halfSize.x * halfSize.y, 1e-3));
    float3 c = float3(0.0);
    c.r += sampleContent(base + spread, baseCoord).r / 3.5;
    float3 s1 = sampleContent(base + spread * (2.0 / 3.0), baseCoord);
    c.r += s1.r / 3.5; c.g += s1.g / 7.0;
    float3 s2 = sampleContent(base + spread * (1.0 / 3.0), baseCoord);
    c.r += s2.r / 3.5; c.g += s2.g / 3.5;
    c.g += sampleContent(base, baseCoord).g / 3.5;
    float3 s4 = sampleContent(base - spread * (1.0 / 3.0), baseCoord);
    c.g += s4.g / 3.5; c.b += s4.b / 3.0;
    c.b += sampleContent(base - spread * (2.0 / 3.0), baseCoord).b / 3.0;
    float3 s6 = sampleContent(base - spread, baseCoord);
    c.r += s6.r / 7.0; c.b += s6.b / 3.0;
    return c;
}
""" + GLASS_COLOR_PROCESS + """

half4 main(float2 fragCoord) {
    float2 shapeSize = max(uShapeRect.zw - uShapeRect.xy, float2(1.0));
    float2 halfSize = shapeSize * 0.5;
    float2 p = fragCoord - (uShapeRect.xy + uShapeRect.zw) * 0.5;
    float2 nrm;
    float sd = glassSd(p, halfSize, uEdgePx + 2.0, nrm);
    if (sd > 0.0) { return half4(0.0); }

    float x = clamp(-sd / max(uEdgePx, 1e-3), 0.0, 1.0);
    float2 cd = circleAt(x);
    float circle = cd.x;
    float a = max(1.0 - circle, 1e-6);
    float w = (x >= 0.85)
        ? 1.0
        : (uEdgePow == 4.0 ? 1.0 - (a * a) * (a * a) : 1.0 - pow(a, uEdgePow));
    float nmlZ = (x >= 0.85) ? 1.0 : circle;

    bool inner = (1.0 - w) <= 0.000001;
    float g = inner ? 0.0 : uEdgePow * ((1.0 - w) / a) * cd.y;
    g = min(g, 64.0);

    float finalAlpha = inner ? 1.0 : smoothstep(0.0, uNmlZAAThreshold, nmlZ);

    float2 nxy = inner ? float2(0.0) : nrm * g;
    float3 normal = inner
        ? float3(0.0, 0.0, 1.0)
        : normalize(float3(nxy.x, nxy.y, 1.0));

    float4 centerSample = sampleContentRGBA(fragCoord);
    float coverage = smoothstep(0.0, 0.25, centerSample.a);

    float3 refractionCol;
    if (inner) {
        refractionCol = sampleColorRGBA(fragCoord, fragCoord).rgb;
    } else if (uLiquid > 0.5) {
        refractionCol = sampleLiquidContent(fragCoord, p, halfSize, nrm, sd);
    } else {
        float3 refractDir = miRefract(float3(0.0, 0.0, -1.0), normal, 1.0 / uIOR);
        float refractThickness = mix((uThicknessPx - uEdgePx) * 2.0, uThicknessPx * 2.0, w);
        refractThickness *= step(0.5, uThicknessPx);
        refractionCol = sampleContent(fragCoord + refractDir.xy * refractThickness, fragCoord);
    }

    float3 materialRgb;
    float edgeGate = liquidEdgeGate(x);
    if (inner) {
        materialRgb = refractionCol;
    } else {
        float2 refractXY = 2.0 * normal.z * normal.xy;
        float3 reflectionCol = sampleContent(
            fragCoord + refractXY * (uReflectOffsetPx * (1.0 - w)), fragCoord
        );
        materialRgb = mix(refractionCol, reflectionCol, (1.0 - nmlZ) * uReflStrength * edgeGate);
        materialRgb = addLight(materialRgb, reflectionCol, (1.0 - w) * uReflLighten * edgeGate);
    }

    float3 bigCol = contentBig(fragCoord, sampleColorRGBA(fragCoord, fragCoord).rgb);

    float4 glassMaterial = processGlassColor(materialRgb, bigCol);

    float tEdge = smoothstep(0.0, 1.0, (fragCoord.y - uShapeRect.y) / max(shapeSize.y, 1.0));
    glassMaterial.rgb += tEdge * tEdge * uInnerBottom;

    if (!inner && uEdgeHighlight > 0.5) {
        float4 lit = processLighting(glassMaterial, normal, x, uLightFalloff);
        glassMaterial = mix(glassMaterial, lit, edgeGate);
    }

    if (uUsePowGate > 0.5) {
        glassMaterial = pow(glassMaterial, float4(uColorPow));
    }
    glassMaterial.rgb = mix(clamp(glassMaterial.rgb, float3(0.0), float3(1.0)), uGlassColor.rgb, uUnshade);
    // 空内容处 coverage 为 0：整块玻璃透明，透出真实背景，而不是画成纯黑
    glassMaterial.a *= uAlpha * finalAlpha * coverage;

    return half4(glassMaterial.rgb * glassMaterial.a, glassMaterial.a);
}
"""
