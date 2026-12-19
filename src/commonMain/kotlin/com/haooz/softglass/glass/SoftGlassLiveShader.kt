package com.haooz.softglass.glass

/** 实时录制路径的 shader：采样控件脚下的真实内容。 */
val SOFT_GLASS_LIVE_SHADER = GLASS_SDF + GLASS_MELT + GLASS_LIQUID + """
uniform shader content;

uniform float4 uCfg0;
uniform float4 uCfg1;
uniform float4 uCfg2;
uniform float4 uCfg3;
uniform float4 uCfg4;
uniform float4 uCfg5;
uniform float4 uCfg6;

uniform float4 uShapeRect;

uniform float4 uGlassColor;
uniform float3 uLightDir;

uniform float2 uDarkerRange;
uniform float4 uLuminance;

const float3 GLASS_LUMA = float3(0.2126, 0.7152, 0.0722);

float luma(float3 c) { return dot(c, GLASS_LUMA); }

// 采样默认落在面板矩形内。采样层为了模糊向外多铺了一圈，那一圈只服务模糊；
// 折射 / 反射若取到它，边缘会吸到面板外侧的内容，出现一条暗带。
// 融球开启时 uMeltBleed = 外扩量：桥面与水滴本来就画在面板外，必须能采到那一圈的
// 真实内容，否则桥会拉出面板边缘的最后一列像素。
float4 sampleContentRGBA(float2 p) {
    float2 lo = uShapeRect.xy + 0.5 - float2(uMeltBleed);
    float2 hi = uShapeRect.zw - 0.5 + float2(uMeltBleed);
    float4 s = content.eval(clamp(p, lo, hi));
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
    float angleFactor = clamp(1.0 - sqrt(max(1.0 - d, 0.0)) * uCfg3.y, 0.0, 1.0);
    return max(d, 0.0) * intensity * angleFactor;
}

float4 processLightingLook(float4 color, float3 normal, float x, float falloffEnd,
        float intensity, float opposite) {
    float3 lightNormal = float3(normal.x, -normal.y, normal.z);
    float l1 = calculateLighting(lightNormal, uLightDir, intensity);
    float l2 = calculateLighting(lightNormal, uLightDir * float3(-1.0, -1.0, 1.0), opposite);
    float mask = (falloffEnd >= 0.999)
        ? 1.0
        : 1.0 - smoothstep(0.0, max(falloffEnd, 1e-3), x);
    float lightenParam = (l1 + l2) * 2.0 * dynamicAdd(color.rgb) * mask;
    return hsvv(color, lightenParam);
}

float4 processLighting(float4 color, float3 normal, float x, float falloffEnd) {
    return processLightingLook(color, normal, x, falloffEnd, uCfg3.z, uCfg3.w);
}

// 液态折射：直接在屏幕 px 里位移采样脚下内容；色散权重与参考实现逐项一致。
float3 sampleLiquidContent(float2 baseCoord, float2 p, float2 halfSize, float2 nrm, float sd) {
    float2 offset = liquidRefractOffset(p, nrm, sd);
    float2 base = baseCoord + offset;
    if (uLiquid1.x <= 0.0) { return sampleContent(base, baseCoord); }

    float2 spread = offset * (uLiquid1.x * (p.x * p.y) / max(halfSize.x * halfSize.y, 1e-3));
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
""" + GLASS_COLOR_LOOK + """

float glassSpotLuma(float3 c) { return dot(c, float3(0.299, 0.587, 0.114)); }

float glassSpotNoise(float2 p) {
    return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453);
}

float glassSpotSoftLight(float a, float b) {
    float l = b - (1.0 - 2.0 * a) * b * (1.0 - b);
    float h = b + (2.0 * a - 1.0) * (sqrt(b) - b);
    return mix(l, h, step(0.5, a));
}

float glassOverlayChannel(float base, float src) {
    return base <= 0.5
        ? 2.0 * base * src
        : 1.0 - 2.0 * (1.0 - base) * (1.0 - src);
}

float3 glassOverlayColor(float3 base, float3 src, float a) {
    float3 over = float3(
        glassOverlayChannel(base.r, src.r),
        glassOverlayChannel(base.g, src.g),
        glassOverlayChannel(base.b, src.b)
    );
    return mix(base, over, clamp(a, 0.0, 1.0));
}

// 与 InteractiveHighlight 的 SpotlightShader 同一套几何公式，但先只算线性辐亮度：
// 多个光源按融球归属权重混合后，再做一次 clamp / 噪声 / Overlay，和颜色一样先插值后着色。
// p 是面板中心原点的局部 px，pos 是光源相对面板中心的偏移。
float3 glassSpotLightRaw(float2 p, float2 pos, float4 la, float4 lb) {
    float radius = la.z;
    float intensity = la.w;
    if (intensity <= 0.0001 || radius <= 0.0001) { return float3(0.0); }
    float2 delta = p - pos;
    float lightH = radius * max(lb.z, 1e-3);
    float3 L = float3(delta, lightH);
    float dist = length(L);
    L = L / max(dist, 1e-5);
    float diff = max(L.z, 0.0);
    float3 lighting = (lb.x + lb.y * diff) * float3(1.0);
    const float spotIntensity = 1.5;
    float att = 1.0 - smoothstep(0.0, 1.0, dist / radius);
    return lighting * att * spotIntensity * intensity;
}

// 高光使用独立的更宽归属权重。各光源先按权重在线性空间相加，最后只做一次
// 噪声 / softLight / Overlay；噪声坐标跟光源所属节点走，邻接 shader 会落到同一世界位置。
float3 glassApplyLights(float3 color, float2 p, float ws, float4 aw) {
    float3 lighting = float3(0.0);
    float2 noiseCoord = float2(0.0);
    float noiseWeight = 0.0;
    float noiseStrengthWeighted = 0.0;
    float2 selfScale = max(abs(uSelfXform.xy), float2(1e-3));

    float3 l = glassSpotLightRaw(p, uSelfLightA.xy, uSelfLightA, uSelfLightB) * ws;
    float c = glassSpotLuma(l);
    lighting += l;
    noiseCoord += p * c;
    noiseWeight += c;
    noiseStrengthWeighted += uSelfLightB.w * c;

    if (aw.x > 0.0001) {
        float3 ni = glassSpotLightRaw(p, uLightA0.xy, uLightA0, uLightB0) * aw.x;
        float nc = glassSpotLuma(ni);
        float2 ownerCoord = (p * selfScale - uMeltBox0.xy) /
            max(abs(uMeltXform0.xy), float2(1e-3));
        lighting += ni;
        noiseCoord += ownerCoord * nc;
        noiseWeight += nc;
        noiseStrengthWeighted += uLightB0.w * nc;
    }
    if (aw.y > 0.0001) {
        float3 ni = glassSpotLightRaw(p, uLightA1.xy, uLightA1, uLightB1) * aw.y;
        float nc = glassSpotLuma(ni);
        float2 ownerCoord = (p * selfScale - uMeltBox1.xy) /
            max(abs(uMeltXform1.xy), float2(1e-3));
        lighting += ni;
        noiseCoord += ownerCoord * nc;
        noiseWeight += nc;
        noiseStrengthWeighted += uLightB1.w * nc;
    }
    if (aw.z > 0.0001) {
        float3 ni = glassSpotLightRaw(p, uLightA2.xy, uLightA2, uLightB2) * aw.z;
        float nc = glassSpotLuma(ni);
        float2 ownerCoord = (p * selfScale - uMeltBox2.xy) /
            max(abs(uMeltXform2.xy), float2(1e-3));
        lighting += ni;
        noiseCoord += ownerCoord * nc;
        noiseWeight += nc;
        noiseStrengthWeighted += uLightB2.w * nc;
    }
    if (aw.w > 0.0001) {
        float3 ni = glassSpotLightRaw(p, uLightA3.xy, uLightA3, uLightB3) * aw.w;
        float nc = glassSpotLuma(ni);
        float2 ownerCoord = (p * selfScale - uMeltBox3.xy) /
            max(abs(uMeltXform3.xy), float2(1e-3));
        lighting += ni;
        noiseCoord += ownerCoord * nc;
        noiseWeight += nc;
        noiseStrengthWeighted += uLightB3.w * nc;
    }

    float alpha = glassSpotLuma(lighting);
    if (alpha <= 0.0001) { return color; }
    float noiseStrength = noiseWeight > 0.0001 ? noiseStrengthWeighted / noiseWeight : 0.0;
    float noiseOn = step(0.001, noiseStrength);
    float2 uv = (noiseWeight > 0.0001 ? noiseCoord / noiseWeight : p) * 9.259e-4;
    float n = clamp((glassSpotNoise(uv) - 0.5) * noiseStrength + 0.5, 0.0, 1.0);
    float mask = max(max(lighting.r, lighting.g), lighting.b);
    float fadeAlpha = clamp(glassSpotSoftLight(n, mask), 0.0, 1.0);
    float noiseDelta = clamp(abs(fadeAlpha - mask), 0.0, 1.0);
    lighting += float3(noiseDelta) * noiseOn;
    // 原 SpotlightShader 以预乘色输出 (lighting, alpha)，Overlay 混合前等价于
    // 非预乘颜色 = lighting / alpha；直接拿 lighting 当源色会把亮色按钮压暗。
    float3 src = lighting / max(alpha, 1e-4);
    return glassOverlayColor(color, src, clamp(alpha, 0.0, 1.0));
}

half4 main(float2 fragCoord) {
    float2 shapeSize = max(uShapeRect.zw - uShapeRect.xy, float2(1.0));
    float2 halfSize = shapeSize * 0.5;
    float2 p = fragCoord - (uShapeRect.xy + uShapeRect.zw) * 0.5;
    float2 nrm;
    float reach = uCfg0.x + 2.0;
    float sd;
    float4 aw = float4(0.0);
    float selfSd = 0.0;
    float4 nearSide = float4(1e30);
    float lightWs = 1.0;
    float4 lightAw = float4(0.0);
    if (uMeltCount > 0.5 || uDropCount > 0.5) {
        sd = glassMeltField(p, halfSize, reach, nrm, aw, selfSd, nearSide, lightWs, lightAw);
    } else {
        sd = glassSd(p, halfSize, reach, nrm);
    }
    if (sd > 0.0) { return half4(0.0); }

    float x = clamp(-sd / max(uCfg0.x, 1e-3), 0.0, 1.0);
    float2 cd = circleAt(x);
    float circle = cd.x;
    float a = max(1.0 - circle, 1e-6);
    float w = (x >= 0.85)
        ? 1.0
        : (uCfg0.y == 4.0 ? 1.0 - (a * a) * (a * a) : 1.0 - pow(a, uCfg0.y));
    float nmlZ = (x >= 0.85) ? 1.0 : circle;

    bool inner = (1.0 - w) <= 0.000001;
    float g = inner ? 0.0 : uCfg0.y * ((1.0 - w) / a) * cd.y;
    g = min(g, 64.0);

    float finalAlpha = inner ? 1.0 : smoothstep(0.0, uCfg4.x, nmlZ);

    float2 nxy = inner ? float2(0.0) : nrm * g;
    float3 normal = inner
        ? float3(0.0, 0.0, 1.0)
        : normalize(float3(nxy.x, nxy.y, 1.0));

    float4 centerSample = sampleContentRGBA(fragCoord);
    float coverage = smoothstep(0.0, 0.25, centerSample.a);

    float3 refractionCol;
    if (inner) {
        refractionCol = sampleColorRGBA(fragCoord, fragCoord).rgb;
    } else if (uLiquid0.x > 0.5) {
        refractionCol = sampleLiquidContent(fragCoord, p, halfSize, nrm, sd);
    } else {
        float3 refractDir = miRefract(float3(0.0, 0.0, -1.0), normal, 1.0 / uCfg1.y);
        float refractThickness = mix((uCfg0.w - uCfg0.x) * 2.0, uCfg0.w * 2.0, w);
        refractThickness *= step(0.5, uCfg0.w);
        refractionCol = sampleContent(fragCoord + refractDir.xy * refractThickness, fragCoord);
    }

    float3 materialRgb;
    float edgeGate = liquidEdgeGate(x);
    if (inner) {
        materialRgb = refractionCol;
    } else {
        float2 refractXY = 2.0 * normal.z * normal.xy;
        float3 reflectionCol = sampleContent(
            fragCoord + refractXY * (uCfg1.x * (1.0 - w)), fragCoord
        );
        materialRgb = mix(refractionCol, reflectionCol, (1.0 - nmlZ) * uCfg1.z * edgeGate);
        materialRgb = addLight(materialRgb, reflectionCol, (1.0 - w) * uCfg1.w * edgeGate);
    }

    float3 bigCol = contentBig(fragCoord, sampleColorRGBA(fragCoord, fragCoord).rgb);

    // 按并集场归属权重把自身与邻居的外观参数逐像素混合；颈部不再各自独立着色。
    float ws = max(1.0 - aw.x - aw.y - aw.z - aw.w, 0.0);
    GlassLook look;
    look.glassColor = uGlassColor.rgb * ws + uAppA0.rgb * aw.x + uAppA1.rgb * aw.y + uAppA2.rgb * aw.z + uAppA3.rgb * aw.w;
    look.glassColorMix = uGlassColor.a * ws + uAppA0.a * aw.x + uAppA1.a * aw.y + uAppA2.a * aw.z + uAppA3.a * aw.w;
    look.unshade = uCfg6.z * ws + uAppB0.x * aw.x + uAppB1.x * aw.y + uAppB2.x * aw.z + uAppB3.x * aw.w;
    look.saturation = uCfg4.w * ws + uAppB0.y * aw.x + uAppB1.y * aw.y + uAppB2.y * aw.z + uAppB3.y * aw.w;
    look.brightness = uCfg5.x * ws + uAppB0.z * aw.x + uAppB1.z * aw.y + uAppB2.z * aw.z + uAppB3.z * aw.w;
    look.colorPow = uCfg2.x * ws + uAppB0.w * aw.x + uAppB1.w * aw.y + uAppB2.w * aw.z + uAppB3.w * aw.w;
    look.innerWhite = uCfg5.w * ws + uAppC0.x * aw.x + uAppC1.x * aw.y + uAppC2.x * aw.z + uAppC3.x * aw.w;
    look.innerMix = uCfg6.x * ws + uAppC0.y * aw.x + uAppC1.y * aw.y + uAppC2.y * aw.z + uAppC3.y * aw.w;
    look.bodyDensity = uBodyDensity * ws + uAppC0.z * aw.x + uAppC1.z * aw.y + uAppC2.z * aw.z + uAppC3.z * aw.w;
    look.darker = uCfg4.y * ws + uAppC0.w * aw.x + uAppC1.w * aw.y + uAppC2.w * aw.z + uAppC3.w * aw.w;
    look.darkerColor = uDarkerColor * ws + uAppD0.rgb * aw.x + uAppD1.rgb * aw.y + uAppD2.rgb * aw.z + uAppD3.rgb * aw.w;
    look.alpha = uCfg2.y * ws + uAppD0.a * aw.x + uAppD1.a * aw.y + uAppD2.a * aw.z + uAppD3.a * aw.w;
    look.luminanceAmount = uCfg4.z * ws + uAppE0.x * aw.x + uAppE1.x * aw.y + uAppE2.x * aw.z + uAppE3.x * aw.w;
    look.innerBottom = uCfg2.z * ws + uAppE0.y * aw.x + uAppE1.y * aw.y + uAppE2.y * aw.z + uAppE3.y * aw.w;
    look.lightIntensity = uCfg3.z * ws + uAppE0.z * aw.x + uAppE1.z * aw.y + uAppE2.z * aw.z + uAppE3.z * aw.w;
    look.lightOpposite = uCfg3.w * ws + uAppE0.w * aw.x + uAppE1.w * aw.y + uAppE2.w * aw.z + uAppE3.w * aw.w;
    look.luminance = uLuminance * ws + uAppL0 * aw.x + uAppL1 * aw.y + uAppL2 * aw.z + uAppL3 * aw.w;
    look.burn = uCfg6.y * ws + uAppG0.x * aw.x + uAppG1.x * aw.y + uAppG2.x * aw.z + uAppG3.x * aw.w;
    look.edgeHighlight = uCfg2.w * ws + uAppG0.y * aw.x + uAppG1.y * aw.y + uAppG2.y * aw.z + uAppG3.y * aw.w;
    look.bgSat = uCfg5.y * ws + uAppG0.z * aw.x + uAppG1.z * aw.y + uAppG2.z * aw.z + uAppG3.z * aw.w;
    look.bgBri = uCfg5.z * ws + uAppG0.w * aw.x + uAppG1.w * aw.y + uAppG2.w * aw.z + uAppG3.w * aw.w;

    float4 glassMaterial = processGlassColorLook(materialRgb, bigCol, look);

    float tEdge = smoothstep(0.0, 1.0, (fragCoord.y - uShapeRect.y) / max(shapeSize.y, 1.0));
    glassMaterial.rgb += tEdge * tEdge * look.innerBottom;

    if (!inner && look.edgeHighlight > 0.001) {
        float4 lit = processLightingLook(glassMaterial, normal, x, uCfg3.x, look.lightIntensity, look.lightOpposite);
        glassMaterial = mix(glassMaterial, lit, edgeGate * look.edgeHighlight);
    }

    if (uCfg6.w > 0.5) {
        glassMaterial = pow(glassMaterial, float4(look.colorPow));
    }
    glassMaterial.rgb = mix(clamp(glassMaterial.rgb, float3(0.0), float3(1.0)), look.glassColor, look.unshade);
    glassMaterial.rgb = glassApplyLights(glassMaterial.rgb, p, lightWs, lightAw);
    float baseAlpha = clamp(look.alpha, 0.0, 1.0) * finalAlpha * coverage;
    if (uMeltCount > 0.5) {
        glassMaterial.a *= glassMeltCover(p, reach, baseAlpha, selfSd, nearSide);
    }
    glassMaterial.a *= baseAlpha;

    return half4(glassMaterial.rgb * glassMaterial.a, glassMaterial.a);
}
"""
