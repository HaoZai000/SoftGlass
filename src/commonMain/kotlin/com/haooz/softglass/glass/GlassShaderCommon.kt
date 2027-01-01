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
 * 世界坐标下的有符号距离（外正内负）与外法线；几何参数全部显式传入。
 *
 * 自己用全局 uniform 调它（见下面 glassSd）；融球时邻居也用它——邻居必须和它自己算自己
 * 是同一份 G2 场，不然两块玻璃算出来的并集场在桥面差一点点，分界线上就会露出颜色缝。
 *
 * 角部局部系里两个轴都朝形状内部，所以在折回世界系时方向要按 `p` 的象限翻两次。
 * `reach` 之外的像素离角部至少这么远，直边解析解就是精确值。
 *
 * 半径吃掉短边一半时形状走胶囊拓扑：端头是「肩部贝塞尔 + 90° 圆弧 + 对称肩部」，
 * 单角场表达不了，改走 [G2CapsuleField] 的端头场（长轴竖直时把 x / y 换过来）。
 */
float glassG2Sd(float2 p, float2 halfSize, float reach,
        float2 ext, float4 bezA, float4 bezB, float4 ends, float4 arc,
        float capsule, float capEdge, float4 capBez, float2 capA, float capR, float capAxis,
        out float2 nrm) {
    if (capsule > 0.5) {
        // 正方形胶囊的 Path 就是整圆。端点和圆心都无需解肩部贝塞尔。
        if (halfSize.x == halfSize.y) {
            float r = length(p);
            nrm = p / max(r, 1e-6);
            return r - halfSize.x;
        }
        bool vert = capAxis > 0.5;
        float2 ps = vert ? p.yx : p;
        float2 hs = vert ? halfSize.yx : halfSize;
        // 折叠系：x 指向形状内部（越靠端头越负）、y 朝外为正
        float2 q = float2(hs.x - capR - abs(ps.x), abs(ps.y));
        // 直边中段（离端头足够远）：最近点就在水平直边 y = capR 上，解析解与端头场逐位一致，
        // 跳过肩部贝塞尔的 4 轮牛顿迭代（中段像素约占整块的两成到一半）。
        if (q.x >= capEdge) {
            float sx = ps.y < 0.0 ? -1.0 : 1.0;
            nrm = vert ? float2(sx, 0.0) : float2(0.0, sx);
            return q.y - capR;
        }
        float2 ln;
        float sd = capsuleEndSdP(q, capR, capEdge, capBez, capA, ln);
        // 两个轴相对 `p` 的朝向相反：x 是折反的（∂q.x/∂p.x = -sign），y 是折正的，
        // 所以 x 要翻、y 不翻。写反了端头整片背光，高光会跳到光源的对角。
        float2 n = float2(ps.x < 0.0 ? ln.x : -ln.x, ps.y < 0.0 ? -ln.y : ln.y);
        nrm = vert ? n.yx : n;
        return sd;
    }
    float2 ab = halfSize - abs(p);
    // 直边上的垂足可用，且角部到像素的横向距离已大于到直边的距离。
    // 只在靠近角肩时求最近点；倒角带之外沿用原来的距离上限。
    if (ab.x > ext.x + clamp(ab.y, 0.0, reach)) {
        nrm = float2(0.0, p.y < 0.0 ? -1.0 : 1.0);
        return -ab.y;
    }
    if (ab.y > ext.y + clamp(ab.x, 0.0, reach)) {
        nrm = float2(p.x < 0.0 ? -1.0 : 1.0, 0.0);
        return -ab.x;
    }
    float2 ln;
    float sd = g2CornerSdP(ab, ext, bezA, bezB, ends, arc, ln);
    nrm = float2(p.x < 0.0 ? ln.x : -ln.x, p.y < 0.0 ? ln.y : -ln.y);
    return sd;
}

/** 自身形状的 G2 场入口：读本节点的几何 uniform。 */
float glassSd(float2 p, float2 halfSize, float reach, out float2 nrm) {
    return glassG2Sd(p, halfSize, reach, uExt, uBezA, uBezB, uEnds, uArc,
        uCapsule, uCapEdge, uCapBez, uCapA, uCapR, uCapAxis, nrm);
}
"""

internal enum class MeltPass { LIVE, WALLPAPER, SHADOW }

/**
 * 融球（metaball）：自身形状、水滴链与邻居玻璃的 SDF 做 smooth-min 并集。
 *
 * `glassMelt` 是经典多项式 smooth-min：两场距离相等处最多外鼓 `k / 4`，间隙小于 `k / 2` 时成桥。
 * 并集场直接喂给倒角带、法线、折射与方向光，所以桥面高光是连续的，不是两块玻璃拼在一起。
 *
 * 邻居用和它自己完全同一套 G2 几何参数（uNearA..G 每组 28 个 float），不用圆角矩形近似：
 * 近似会让两块玻璃各自算出的并集场差一两个像素，桥面分界带里透出颜色缝。
 * 邻居的 G2 场只在它真能影响并集的像素上求值（先用便宜的 round-box 场做早退判断）。
 * 所有数组都摊平成一维 uniform：两端 RuntimeShader 的按名灌参都不支持数组元素名。
 */
internal fun buildGlassMeltShader(maxNeighbors: Int, pass: MeltPass = MeltPass.LIVE): String {
    require(maxNeighbors in 0..4)
    val comps = arrayOf("x", "y", "z", "w")
    return buildString {
        appendLine("uniform float  uMeltCount;")
        for (i in 0 until maxNeighbors) {
            appendLine("uniform float4 uMeltBox$i;")
        }
        for (i in 0 until maxNeighbors) {
            appendLine("uniform float4 uMeltShape$i;")
        }
        appendLine("// 本节点视觉缩放 (sx, sy, distScale, 0)：按压缩放 / 拖拽拉伸时 G2 并集场统一在 root 像素系里算")
        appendLine("uniform float4 uSelfXform;")
        for (i in 0 until maxNeighbors) {
            appendLine("uniform float4 uMeltXform$i;")
        }
        for (letter in listOf("A", "B", "C", "D", "E", "F", "G")) {
            for (i in 0 until maxNeighbors) {
                appendLine("uniform float4 uNear$letter$i;")
            }
        }
        appendLine("uniform float  uDropCount;")
        for (i in 0 until 4) appendLine("uniform float4 uDrop$i;")
        for (i in 0 until 4) appendLine("uniform float4 uDropR$i;")
        if (pass != MeltPass.SHADOW) appendLine("uniform float  uMeltFade;")
        if (pass == MeltPass.LIVE) {
            appendLine("uniform float  uMeltBleed;")
            appendLine("// 1 = 所有邻居外观与自身一致：直接读自身材质，跳过多路加权混合（结果逐项相等）。")
            appendLine("uniform float  uMeltLookSame;")
            for (letter in listOf("A", "B", "C", "D", "E", "G")) {
                for (i in 0 until maxNeighbors) {
                    appendLine("uniform float4 uApp$letter$i;")
                }
            }
            for (i in 0 until maxNeighbors) appendLine("uniform float4 uAppL$i;")
            appendLine("uniform float4 uSelfLightA;")
            appendLine("uniform float4 uSelfLightB;")
            for (i in 0 until maxNeighbors) appendLine("uniform float4 uLightA$i;")
            for (i in 0 until maxNeighbors) appendLine("uniform float4 uLightB$i;")
        }
        append(
            """
// 经典 smooth-min。k 是桥的软度：越大融合越早、颈部越粗；两场距离相等处最多外鼓 k/4
float glassMelt(float a, float b, float k) {
    float h = clamp(0.5 + 0.5 * (a - b) / k, 0.0, 1.0);
    return mix(a, b, h) - k * h * (1.0 - h);
}

// 邻居局部包围盒的距离下界，和精确场使用同一组轴缩放与距离单位。
float glassNeighborBound(float2 p, float4 box, float4 xf) {
    float2 q = abs(p - box.xy) / max(abs(xf.xy), float2(1e-3)) - box.zw;
    return max(q.x, q.y) * max(xf.z, 1e-3);
}

float glassMeltStep(float sdA, float2 nA, float sdB, float2 nB, float k, out float2 nrm) {
    float h = clamp(0.5 + 0.5 * (sdA - sdB) / k, 0.0, 1.0);
    float sd = mix(sdA, sdB, h) - k * h * (1.0 - h);
    nrm = mix(nA, nB, h);
    return sd;
}

float glassNeighborSd(float2 P, float4 box, float4 shape, float4 xf,
        float4 ga, float4 gb, float4 gc, float4 gd, float4 ge, float4 gf, float4 gg,
        float reach, out float2 nrm) {
    float2 S = max(abs(xf.xy), float2(1e-3));
    float D = max(xf.z, 1e-3);
    float2 q = (P - box.xy) / S;
    float2 nl;
    float sd = glassG2Sd(q, box.zw, reach / D,
        ga.xy,
        float4(ga.zw, gb.xy),
        float4(gb.zw, gc.xy),
        float4(gc.zw, gd.xy),
        float4(gd.zw, ge.xy),
        ge.z, ge.w, gg, gf.zw, gf.x, gf.y,
        nl);
    nrm = normalize(nl / S + float2(1e-6));
    return sd * D;
}

// 在单位圆里做距离下界判断。非等比拉伸时，直接用长半轴加软度会误删椭圆端点。
float glassMeltDrop(float2 p, float sd, inout float2 nrm, float4 drop, float4 radii) {
    float k = max(drop.w, 1e-3);
    float2 r = max(radii.xy, float2(1e-3));
    float2 q = (p - drop.xy) / r;
    float minor = min(r.x, r.y);
    float thresh = 1.0 + (sd + k) / minor;
    if (thresh <= 0.0 || dot(q, q) >= thresh * thresh) { return sd; }
    float d = (length(q) - 1.0) * minor;
    if (d - sd >= k) { return sd; }
    float2 nd = normalize(q / r + float2(1e-5));
    float2 n;
    float outSd = glassMeltStep(d, nd, sd, nrm, k, n);
    nrm = n;
    return outSd;
}

// 自身形状 + 水滴链：水滴逐颗融进主体与前面那颗，出来时是一串，断开时是一颗颗圆球。
float glassMeltSelf(float2 p, float2 halfSize, float reach, out float2 nrm) {
    float sd = glassSd(p, halfSize, reach, nrm);
    if (uDropCount > 0.5) { sd = glassMeltDrop(p, sd, nrm, uDrop0, uDropR0); }
    if (uDropCount > 1.5) { sd = glassMeltDrop(p, sd, nrm, uDrop1, uDropR1); }
    if (uDropCount > 2.5) { sd = glassMeltDrop(p, sd, nrm, uDrop2, uDropR2); }
    if (uDropCount > 3.5) { sd = glassMeltDrop(p, sd, nrm, uDrop3, uDropR3); }
    return sd;
}

"""
        )
        if (pass == MeltPass.SHADOW) return@buildString
        append(
            """
// 混色在远端连续衰减到零，包围盒剔除前已没有贡献。
float glassMeltOwnership(float diff, float tau) {
    float t = diff / tau;
    return exp(clamp(t, -6.0, 8.0)) * smoothstep(-6.0, -4.0, t);
}

// 自身（含水滴，局部系）转成 root 像素系的场与梯度。
float glassMeltSelfW(float2 p, float2 halfSize, float2 S, float D, float reach, out float2 nrm) {
    float2 nl;
    float sd = glassMeltSelf(p, halfSize, reach, nl);
    float m = min(length(nl), 1.0);
    nrm = normalize(nl / max(abs(S), float2(1e-3)) + float2(1e-6)) * m;
    return sd * D;
}

"""
        )
        appendLine("// 自身 + 最多 $maxNeighbors 块靠近的邻居玻璃，全部融成一个身体。")
        appendLine("float glassMeltField(float2 p, float2 halfSize, float reach, out float2 nrm, out float4 aw,")
        appendLine("        out float selfSdOut, out float4 nearSide, out float lightWs, out float4 lightAw) {")
        appendLine("    float2 S = max(abs(uSelfXform.xy), float2(1e-3));")
        appendLine("    float D = max(uSelfXform.z, 1e-3);")
        appendLine("    float2 P = p * S;")
        appendLine("    float2 nW;")
        appendLine("    float selfSd = glassMeltSelfW(p, halfSize, S, D, reach / D, nW);")
        appendLine("    selfSdOut = selfSd;")
        appendLine("    nearSide = float4(1e30);")
        appendLine("    float sdW = selfSd;")
        for (i in 0 until 4) appendLine("    float w$i = 0.0;")
        for (i in 0 until 4) appendLine("    float lw$i = 0.0;")
        val lightSum = (listOf("uSelfLightA.w") + (0 until maxNeighbors).map { "uLightA${it}.w" }).joinToString(" + ")
        if (pass == MeltPass.LIVE) appendLine("    bool lightsActive = $lightSum > 0.0001;")
        for (i in 0 until maxNeighbors) {
            appendLine("    if (uMeltCount > ${i}.5) {")
            appendLine("        float k = max(uMeltShape$i.y, 1e-3);")
            appendLine("        float rough = glassNeighborBound(P, uMeltBox$i, uMeltXform$i);")
            if (pass == MeltPass.LIVE) {
                appendLine("        float colorTau = uMeltLookSame > 0.5 ? 0.0 : clamp(0.39 * k, 3.6, 10.0);")
                appendLine("        float lightTau = lightsActive ? clamp(0.75 * k, 18.0, 36.0) : 0.0;")
                appendLine("        float extent = max(max(k, uMeltFade), 6.0 * max(colorTau, lightTau));")
            } else {
                appendLine("        float extent = max(k, uMeltFade);")
            }
            appendLine("        if (rough - selfSd < extent) {")
            appendLine("            float2 nn = float2(0.0); float2 n = float2(0.0);")
            appendLine("            float d = glassNeighborSd(P, uMeltBox$i, uMeltShape$i, uMeltXform$i,")
            appendLine("                uNearA$i, uNearB$i, uNearC$i, uNearD$i, uNearE$i, uNearF$i, uNearG$i, reach, nn);")
            appendLine("            float diff = selfSd - d;")
            if (pass == MeltPass.LIVE) {
                appendLine("            if (lightsActive) lw$i = uMeltShape$i.w * glassMeltOwnership(diff, lightTau);")
                appendLine("            if (uMeltLookSame < 0.5) w$i = uMeltShape$i.w * glassMeltOwnership(diff, colorTau);")
            }
            appendLine("            nearSide.${comps[i]} = diff;")
            appendLine("            sdW = glassMeltStep(d, nn, sdW, nW, k, n);")
            appendLine("            nW = n;")
            appendLine("        } else {")
            appendLine("            nearSide.${comps[i]} = -1e25;")
            appendLine("        }")
            appendLine("    }")
        }
        appendLine("    float sw = 1.0 + w0 + w1 + w2 + w3;")
        appendLine("    aw = float4(w0, w1, w2, w3) / max(sw, 1e-5);")
        appendLine("    float lsw = 1.0 + lw0 + lw1 + lw2 + lw3;")
        appendLine("    lightWs = 1.0 / max(lsw, 1e-5);")
        appendLine("    lightAw = float4(lw0, lw1, lw2, lw3) / max(lsw, 1e-5);")
        appendLine("    nrm = nW * S / D;")
        appendLine("    return sdW / D;")
        appendLine("}")
        appendLine()
        append(
            """
// 颈部两侧法线相抵时，smooth-min 的场值低估了到外轮廓的距离。
// 仅在梯度变短的区域将覆盖率过渡到一像素抗锯齿，避免在桥面内部漏出背景。
float glassMeltAlpha(float alpha, float sd, float2 nrm) {
    if (alpha >= 1.0) { return alpha; }
    float D = max(uSelfXform.z, 1e-3);
    float2 gradient = nrm * D / max(abs(uSelfXform.xy), float2(1e-3));
    float edge = smoothstep(0.0, 1.0, -sd * D);
    return mix(max(edge, alpha), alpha, smoothstep(0.0, 1.0, dot(gradient, gradient)));
}

// 单个邻居的分界系数（root 像素系）
float glassCoverTerm(float4 shape, float fade, float baseAlpha, float side) {
    if (side < -1e24) { return 1.0; }
    if (shape.z > 0.5) {
        float cN = smoothstep(-fade, fade, side);
        return clamp((1.0 - cN) / max(1.0 - baseAlpha * cN, 1e-5), 0.0, 1.0);
    }
    return 1.0 - smoothstep(-fade, fade, side);
}

float glassMeltCover(float2 p, float reach, float baseAlpha, float selfSdW, float4 nearSide) {
    float cover = 1.0;
"""
        )
        for (i in 0 until maxNeighbors) {
            appendLine("    if (uMeltCount > ${i}.5) {")
            appendLine("        cover *= glassCoverTerm(uMeltShape$i, uMeltFade, baseAlpha, nearSide.${comps[i]});")
            appendLine("    }")
        }
        appendLine("    return cover;")
        appendLine("}")
        // 相邻面板局部 y 方向的渐变在分界处会从 1 跳回 0，按同一距离差在接触带内过渡。
        appendLine("float glassMeltBottom(float2 p, float4 side, float weight) {")
        for (i in 0 until maxNeighbors) {
            appendLine("    if (uMeltCount > ${i}.5 && side.${comps[i]} > -uMeltShape$i.y) {")
            appendLine("        float halfY = uMeltBox$i.w * uMeltXform$i.y;")
            appendLine("        float y = p.y * uSelfXform.y - uMeltBox$i.y;")
            appendLine("        float t = smoothstep(-halfY, halfY, y);")
            appendLine("        float k = max(uMeltShape$i.y, 1e-3);")
            appendLine("        weight = mix(weight, t * t, smoothstep(-k, k, side.${comps[i]}));")
            appendLine("    }")
        }
        appendLine("    return weight;")
        appendLine("}")
    }
}

/** 液态玻璃折射位移场：沿外法线向内采样 */
internal val GLASS_LIQUID = """
uniform float4 uLiquid0;
uniform float4 uLiquid1;

float liquidCircleMap(float t) {
    t = clamp(t, 0.0, 1.0);
    return 1.0 - sqrt(max(1.0 - t * t, 0.0));
}

float liquidEdgeGate(float x) {
    if (uLiquid0.x <= 0.5) { return 1.0; }
    return 1.0 - smoothstep(uLiquid1.y * 0.45, uLiquid1.y, x);
}

float2 liquidRefractOffset(float2 p, float2 nrm, float sd) {
    float band = clamp(-sd / max(uLiquid0.y, 1e-3), 0.0, 1.0);
    float amount = -liquidCircleMap(1.0 - band) * uLiquid0.z;
    float2 radial = p / max(length(p), 1e-3);
    float2 dir = nrm + uLiquid0.w * radial;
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

/** 调色共享块：玻璃外观、结构体与按外观权重渲染的入口（live / body 共用）。 */
internal val GLASS_COLOR_LOOK = """
uniform float3 uDarkerColor;
uniform float uBodyDensity;

float glassLuma(float3 c) { return dot(c, GLASS_LUMA); }

float3 glassAdjust(float3 c, float sat, float bri) {
    float l = dot(c, float3(0.2125, 0.7153, 0.0721));
    return mix(float3(l), c, sat) + bri;
}

struct GlassLook {
    float3 glassColor;
    float glassColorMix;
    float unshade;
    float saturation;
    float brightness;
    float colorPow;
    float innerWhite;
    float innerMix;
    float bodyDensity;
    float darker;
    float3 darkerColor;
    float alpha;
    float luminanceAmount;
    float innerBottom;
    float lightIntensity;
    float lightOpposite;
    float burn;
    float bgSat;
    float bgBri;
    float4 luminance;
    float edgeHighlight;
};

float3 glassDarkerLook(float3 c, float darker, float3 darkerColor, float2 range) {
    float k = mix(0.0, darker, smoothstep(range.x, range.y, glassLuma(c)));
    return mix(c, darkerColor, k);
}

float4 processGlassColorLook(float3 refractCol, float3 bigCol, GlassLook look) {
    float3 c = glassDarkerLook(refractCol, look.darker, look.darkerColor, uDarkerRange);
    float l = clamp(glassLuma(c), 0.0, 1.0);
    float lc = ((look.luminance.x * l + look.luminance.y) * l + look.luminance.z) * l + look.luminance.w;
    float curve = clamp(lc, 0.0, 1.0) / max(l, 0.01) * smoothstep(0.0, 0.1, l);
    c = c * mix(1.0, curve, look.luminanceAmount);
    c = glassAdjust(c, look.saturation, look.brightness);

    float3 b = glassDarkerLook(bigCol, look.darker, look.darkerColor, uDarkerRange);
    b = glassAdjust(b, look.bgSat, look.bgBri);
    b = mix(b, float3(1.0), look.innerWhite);

    float lumin = clamp(glassLuma(b), 0.0, 1.0);
    float tBurn = (look.burn <= 0.0) ? 1.0 : pow(lumin, look.burn);
    tBurn -= 0.5;
    // 玻璃体浓度：ratio 同时决定乘法压暗量（gcr）与内区混色量（im），
    // 1 = 参考实现的密度；越小越接近纯窗口。
    float ratio = 0.8 * mix(lumin, 1.0, 1.587 * tBurn * tBurn * tBurn + 0.5) * look.bodyDensity;

    float3 gcr = mix(float3(1.0), b, ratio);
    float m = (gcr.r + gcr.g + gcr.b) / 3.0;
    float gmask = smoothstep(0.0, 0.4, length(b - float3(m)));
    gcr = mix(float3(m), gcr, gmask);
    gcr = mix(gcr, look.glassColor, look.glassColorMix);

    float im = look.innerMix * ratio;
    c = mix(c * gcr, gcr, im);
    return float4(clamp(c, float3(0.0), float3(1.0)), 1.0);
}
"""

/** 主体 shader 专用的旧调色入口（直接读标量 uniform，不供 live 使用）。 */
internal val GLASS_COLOR_PROCESS = GLASS_COLOR_LOOK + """
float3 glassDarker(float3 c) {
    float k = mix(0.0, uDarker, smoothstep(uDarkerRange.x, uDarkerRange.y, glassLuma(c)));
    return mix(c, uDarkerColor, k);
}

float4 processGlassColor(float3 refractCol, float3 bigCol) {
    GlassLook look;
    look.glassColor = uGlassColor.rgb;
    look.glassColorMix = uGlassColor.a;
    look.unshade = uUnshade;
    look.saturation = uSaturation;
    look.brightness = uBrightness;
    look.colorPow = uColorPow;
    look.innerWhite = uInnerWhite;
    look.innerMix = uInnerMix;
    look.bodyDensity = uBodyDensity;
    look.darker = uDarker;
    look.darkerColor = uDarkerColor;
    look.alpha = uAlpha;
    look.luminanceAmount = uLuminanceAmount;
    look.innerBottom = uInnerBottom;
    look.lightIntensity = uLightIntensity;
    look.lightOpposite = uLightOpposite;
    look.burn = uBurn;
    look.bgSat = uBgSat;
    look.bgBri = uBgBri;
    look.luminance = uLuminance;
    look.edgeHighlight = uEdgeHighlight;
    return processGlassColorLook(refractCol, bigCol, look);
}
"""
