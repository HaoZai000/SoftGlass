package com.haooz.softglass.glass

/** 实时玻璃共用段：采样、SDF、折射、光线与液态位移；不含融球邻居代码。 */
private val SOFT_GLASS_LIVE_CORE = """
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
"""

/** 自身材质参数打包成调色结构体。 */
private val SOFT_GLASS_LIVE_SELF_LOOK = """
GlassLook glassSelfLook() {
    GlassLook look;
    look.glassColor = uGlassColor.rgb;
    look.glassColorMix = uGlassColor.a;
    look.unshade = uCfg6.z;
    look.saturation = uCfg4.w;
    look.brightness = uCfg5.x;
    look.colorPow = uCfg2.x;
    look.innerWhite = uCfg5.w;
    look.innerMix = uCfg6.x;
    look.bodyDensity = uBodyDensity;
    look.darker = uCfg4.y;
    look.darkerColor = uDarkerColor;
    look.alpha = uCfg2.y;
    look.luminanceAmount = uCfg4.z;
    look.innerBottom = uCfg2.z;
    look.lightIntensity = uCfg3.z;
    look.lightOpposite = uCfg3.w;
    look.burn = uCfg6.y;
    look.bgSat = uCfg5.y;
    look.bgBri = uCfg5.z;
    look.luminance = uLuminance;
    look.edgeHighlight = uCfg2.w;
    return look;
}
"""

/** 无邻居、无水滴、无按压光斑的独立轻量程序；保留给直接取源码的调用方。 */
// 标准 runtimeShaderEffect 入口已统一复用 SELF_LIGHT 程序，避免普通态与首次按压各编译一份管线。
val SOFT_GLASS_LIVE_PLAIN_SHADER = GLASS_SDF + GLASS_LIQUID + """
uniform float uMeltBleed;
""" + SOFT_GLASS_LIVE_CORE + GLASS_COLOR_LOOK + SOFT_GLASS_LIVE_SELF_LOOK + """
half4 main(float2 fragCoord) {
    float2 shapeSize = max(uShapeRect.zw - uShapeRect.xy, float2(1.0));
    float2 halfSize = shapeSize * 0.5;
    float2 p = fragCoord - (uShapeRect.xy + uShapeRect.zw) * 0.5;
    float2 nrm;
    float sd = glassSd(p, halfSize, uCfg0.x + 2.0, nrm);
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
    float3 normal = inner ? float3(0.0, 0.0, 1.0) : normalize(float3(nxy.x, nxy.y, 1.0));

    float4 centerSample = sampleContentRGBA(fragCoord);
    float coverage = smoothstep(0.0, 0.25, centerSample.a);

    float3 refractionCol;
    if (inner) {
        refractionCol = centerSample.rgb;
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
        float3 reflectionCol = sampleContent(fragCoord + refractXY * (uCfg1.x * (1.0 - w)), fragCoord);
        materialRgb = mix(refractionCol, reflectionCol, (1.0 - nmlZ) * uCfg1.z * edgeGate);
        materialRgb = addLight(materialRgb, reflectionCol, (1.0 - w) * uCfg1.w * edgeGate);
    }

    float3 bigCol = contentBig(fragCoord, centerSample.rgb);
    GlassLook look = glassSelfLook();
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
    float baseAlpha = clamp(look.alpha, 0.0, 1.0) * finalAlpha * coverage;
    glassMaterial.a *= baseAlpha;
    return half4(glassMaterial.rgb * glassMaterial.a, glassMaterial.a);
}
"""

/**
 * 实时玻璃的常规程序：未按压时零光强分支原样返回调色结果，按压时叠加与完整路径相同的光斑公式。
 * 普通态和首次按压共用这一份程序，不包含融球邻居、外观数组或水滴代码。
 */
val SOFT_GLASS_LIVE_SELF_LIGHT_SHADER = GLASS_SDF + GLASS_LIQUID + """
uniform float uMeltBleed;
uniform float4 uSelfLightA;
uniform float4 uSelfLightB;
""" + SOFT_GLASS_LIVE_CORE + GLASS_COLOR_LOOK + SOFT_GLASS_LIVE_SELF_LOOK + """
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

float3 glassApplySelfLight(float3 color, float2 p) {
    float3 lighting = glassSpotLightRaw(p, uSelfLightA.xy, uSelfLightA, uSelfLightB);
    float alpha = glassSpotLuma(lighting);
    if (alpha <= 0.0001) { return color; }
    float2 noiseCoord = p * alpha;
    float noiseWeight = alpha;
    float noiseStrengthWeighted = uSelfLightB.w * alpha;
    float noiseStrength = noiseWeight > 0.0001 ? noiseStrengthWeighted / noiseWeight : 0.0;
    float noiseOn = step(0.001, noiseStrength);
    float2 uv = (noiseWeight > 0.0001 ? noiseCoord / noiseWeight : p) * 9.259e-4;
    float n = clamp((glassSpotNoise(uv) - 0.5) * noiseStrength + 0.5, 0.0, 1.0);
    float mask = max(max(lighting.r, lighting.g), lighting.b);
    float fadeAlpha = clamp(glassSpotSoftLight(n, mask), 0.0, 1.0);
    float noiseDelta = clamp(abs(fadeAlpha - mask), 0.0, 1.0);
    lighting += float3(noiseDelta) * noiseOn;
    float3 src = lighting / max(alpha, 1e-4);
    return glassOverlayColor(color, src, clamp(alpha, 0.0, 1.0));
}

half4 main(float2 fragCoord) {
    float2 shapeSize = max(uShapeRect.zw - uShapeRect.xy, float2(1.0));
    float2 halfSize = shapeSize * 0.5;
    float2 p = fragCoord - (uShapeRect.xy + uShapeRect.zw) * 0.5;
    float2 nrm;
    float sd = glassSd(p, halfSize, uCfg0.x + 2.0, nrm);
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
    float3 normal = inner ? float3(0.0, 0.0, 1.0) : normalize(float3(nxy.x, nxy.y, 1.0));

    float4 centerSample = sampleContentRGBA(fragCoord);
    float coverage = smoothstep(0.0, 0.25, centerSample.a);

    float3 refractionCol;
    if (inner) {
        refractionCol = centerSample.rgb;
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
        float3 reflectionCol = sampleContent(fragCoord + refractXY * (uCfg1.x * (1.0 - w)), fragCoord);
        materialRgb = mix(refractionCol, reflectionCol, (1.0 - nmlZ) * uCfg1.z * edgeGate);
        materialRgb = addLight(materialRgb, reflectionCol, (1.0 - w) * uCfg1.w * edgeGate);
    }

    float3 bigCol = contentBig(fragCoord, centerSample.rgb);
    GlassLook look = glassSelfLook();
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
    if (uSelfLightA.w > 0.0001) { glassMaterial.rgb = glassApplySelfLight(glassMaterial.rgb, p); }
    float baseAlpha = clamp(look.alpha, 0.0, 1.0) * finalAlpha * coverage;
    glassMaterial.a *= baseAlpha;
    return half4(glassMaterial.rgb * glassMaterial.a, glassMaterial.a);
}
"""

/**
 * 生成最多 [maxNeighbors] 个邻居的实时融球程序。
 * maxNeighbors=1 时只声明一套邻居几何 / 外观 / 光源 uniform，避免低端 GPU 为三个空槽付费。
 */
internal fun buildSoftGlassLiveMeltShader(maxNeighbors: Int): String {
    require(maxNeighbors in 0..4)
    val comps = arrayOf("x", "y", "z", "w")
    return buildString {
        append(GLASS_SDF)
        append(buildGlassMeltShader(maxNeighbors))
        append(GLASS_LIQUID)
        append(SOFT_GLASS_LIVE_CORE)
        append(GLASS_COLOR_LOOK)
        append(
            """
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
"""
        )
        appendLine("float3 glassApplyLights(float3 color, float2 p, float ws, float4 aw) {")
        val clears = listOf("uSelfLightA.w <= 0.0001") +
            (0 until maxNeighbors).map { "aw.${comps[it]} <= 0.0001" }
        appendLine("    if (${clears.joinToString(" && ")}) return color;")
        appendLine("    float3 lighting = float3(0.0);")
        appendLine("    float2 noiseCoord = float2(0.0);")
        appendLine("    float noiseWeight = 0.0;")
        appendLine("    float noiseStrengthWeighted = 0.0;")
        appendLine("    float2 selfScale = max(abs(uSelfXform.xy), float2(1e-3));")
        appendLine("    float3 l = float3(0.0);")
        appendLine("    float c = 0.0;")
        appendLine("    if (uSelfLightA.w > 0.0001) {")
        appendLine("        float2 selfDelta = p - uSelfLightA.xy;")
        appendLine("        if (dot(selfDelta, selfDelta) < uSelfLightA.z * uSelfLightA.z) {")
        appendLine("            l = glassSpotLightRaw(p, uSelfLightA.xy, uSelfLightA, uSelfLightB) * ws;")
        appendLine("            c = glassSpotLuma(l);")
        appendLine("        }")
        appendLine("    }")
        appendLine("    lighting += l;")
        appendLine("    noiseCoord += p * c;")
        appendLine("    noiseWeight += c;")
        appendLine("    noiseStrengthWeighted += uSelfLightB.w * c;")
        for (i in 0 until maxNeighbors) {
            val comp = comps[i]
            appendLine("    if (aw.$comp > 0.0001) {")
            appendLine("        float2 lightDelta$i = p - uLightA$i.xy;")
            appendLine("        if (dot(lightDelta$i, lightDelta$i) < uLightA$i.z * uLightA$i.z) {")
            appendLine("            float3 ni = glassSpotLightRaw(p, uLightA$i.xy, uLightA$i, uLightB$i) * aw.$comp;")
            appendLine("            float nc = glassSpotLuma(ni);")
            appendLine("            float2 ownerCoord = (p * selfScale - uMeltBox$i.xy) /")
            appendLine("                max(abs(uMeltXform$i.xy), float2(1e-3));")
            appendLine("            lighting += ni;")
            appendLine("            noiseCoord += ownerCoord * nc;")
            appendLine("            noiseWeight += nc;")
            appendLine("            noiseStrengthWeighted += uLightB$i.w * nc;")
            appendLine("        }")
            appendLine("    }")
        }
        appendLine("    float alpha = glassSpotLuma(lighting);")
        appendLine("    if (alpha <= 0.0001) { return color; }")
        appendLine("    float noiseStrength = noiseWeight > 0.0001 ? noiseStrengthWeighted / noiseWeight : 0.0;")
        appendLine("    float noiseOn = step(0.001, noiseStrength);")
        appendLine("    float2 uv = (noiseWeight > 0.0001 ? noiseCoord / noiseWeight : p) * 9.259e-4;")
        appendLine("    float n = clamp((glassSpotNoise(uv) - 0.5) * noiseStrength + 0.5, 0.0, 1.0);")
        appendLine("    float mask = max(max(lighting.r, lighting.g), lighting.b);")
        appendLine("    float fadeAlpha = clamp(glassSpotSoftLight(n, mask), 0.0, 1.0);")
        appendLine("    float noiseDelta = clamp(abs(fadeAlpha - mask), 0.0, 1.0);")
        appendLine("    lighting += float3(noiseDelta) * noiseOn;")
        appendLine("    float3 src = lighting / max(alpha, 1e-4);")
        appendLine("    return glassOverlayColor(color, src, clamp(alpha, 0.0, 1.0));")
        appendLine("}")
        append(SOFT_GLASS_LIVE_SELF_LOOK)
        appendLine("GlassLook glassMeltedLook(float4 aw) {")
        val wsExpr = (0 until maxNeighbors).joinToString(" ") { "- aw.${comps[it]}" }
        appendLine("    float ws = max(1.0 $wsExpr, 0.0);")
        appendLine("    GlassLook look;")
        fun emit(name: String, self: String, neighbor: (Int, String) -> String) {
            val terms = (0 until maxNeighbors).joinToString("") { " + ${neighbor(it, comps[it])}" }
            appendLine("    look.$name = $self * ws$terms;")
        }
        emit("glassColor", "uGlassColor.rgb") { i, _ -> "uAppA$i.rgb * aw.${comps[i]}" }
        emit("glassColorMix", "uGlassColor.a") { i, _ -> "uAppA$i.a * aw.${comps[i]}" }
        emit("unshade", "uCfg6.z") { i, _ -> "uAppB$i.x * aw.${comps[i]}" }
        emit("saturation", "uCfg4.w") { i, _ -> "uAppB$i.y * aw.${comps[i]}" }
        emit("brightness", "uCfg5.x") { i, _ -> "uAppB$i.z * aw.${comps[i]}" }
        emit("colorPow", "uCfg2.x") { i, _ -> "uAppB$i.w * aw.${comps[i]}" }
        emit("innerWhite", "uCfg5.w") { i, _ -> "uAppC$i.x * aw.${comps[i]}" }
        emit("innerMix", "uCfg6.x") { i, _ -> "uAppC$i.y * aw.${comps[i]}" }
        emit("bodyDensity", "uBodyDensity") { i, _ -> "uAppC$i.z * aw.${comps[i]}" }
        emit("darker", "uCfg4.y") { i, _ -> "uAppC$i.w * aw.${comps[i]}" }
        emit("darkerColor", "uDarkerColor") { i, _ -> "uAppD$i.rgb * aw.${comps[i]}" }
        emit("alpha", "uCfg2.y") { i, _ -> "uAppD$i.a * aw.${comps[i]}" }
        emit("luminanceAmount", "uCfg4.z") { i, _ -> "uAppE$i.x * aw.${comps[i]}" }
        emit("innerBottom", "uCfg2.z") { i, _ -> "uAppE$i.y * aw.${comps[i]}" }
        emit("lightIntensity", "uCfg3.z") { i, _ -> "uAppE$i.z * aw.${comps[i]}" }
        emit("lightOpposite", "uCfg3.w") { i, _ -> "uAppE$i.w * aw.${comps[i]}" }
        emit("luminance", "uLuminance") { i, _ -> "uAppL$i * aw.${comps[i]}" }
        emit("burn", "uCfg6.y") { i, _ -> "uAppG$i.x * aw.${comps[i]}" }
        emit("edgeHighlight", "uCfg2.w") { i, _ -> "uAppG$i.y * aw.${comps[i]}" }
        emit("bgSat", "uCfg5.y") { i, _ -> "uAppG$i.z * aw.${comps[i]}" }
        emit("bgBri", "uCfg5.z") { i, _ -> "uAppG$i.w * aw.${comps[i]}" }
        appendLine("    return look;")
        appendLine("}")
        val lightGuard = (listOf("uSelfLightA.w") + (0 until maxNeighbors).map { "uLightA$it.w" })
            .joinToString(" > 0.0001 || ") + " > 0.0001"
        append(
            """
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
        refractionCol = centerSample.rgb;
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

    float3 bigCol = contentBig(fragCoord, centerSample.rgb);

    // 桥面通常只占面板很小一块；权重为 0 的像素直接读自身材质，避免整块面板做四路加权。
    // 所有邻居外观与自身一致时（uMeltLookSame）同样直接读自身材质：加权和恒等于自身。
    float awMax = max(max(aw.x, aw.y), max(aw.z, aw.w));
    GlassLook look = uMeltCount > 0.5 && uMeltLookSame < 0.5 && awMax > 0.001
        ? glassMeltedLook(aw)
        : glassSelfLook();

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
    if ($lightGuard) {
        glassMaterial.rgb = glassApplyLights(glassMaterial.rgb, p, lightWs, lightAw);
    }
    float baseAlpha = clamp(look.alpha, 0.0, 1.0) * finalAlpha * coverage;
    if (uMeltCount > 0.5) {
        glassMaterial.a *= glassMeltCover(p, reach, baseAlpha, selfSd, nearSide);
    }
    glassMaterial.a *= baseAlpha;

    return half4(glassMaterial.rgb * glassMaterial.a, glassMaterial.a);
}
"""
        )
    }
}

private val SOFT_GLASS_LIVE_MELT_CACHE = arrayOfNulls<String>(5)

/** 按实际邻居数（0 = 仅水滴）按需生成；缓存键与 uniform 槽数严格对应。 */
internal fun softGlassLiveMeltShader(maxNeighbors: Int): String {
    require(maxNeighbors in 0..4)
    return SOFT_GLASS_LIVE_MELT_CACHE[maxNeighbors]
        ?: buildSoftGlassLiveMeltShader(maxNeighbors).also { SOFT_GLASS_LIVE_MELT_CACHE[maxNeighbors] = it }
}

/** 融球 / 水滴 / 邻居高光的完整四邻居程序，供直接引用与兼容测试使用。 */
val SOFT_GLASS_LIVE_SHADER: String by lazy { softGlassLiveMeltShader(4) }
