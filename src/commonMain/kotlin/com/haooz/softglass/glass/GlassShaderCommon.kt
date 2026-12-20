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
        bool vert = capAxis > 0.5;
        float2 ps = vert ? p.yx : p;
        float2 hs = vert ? halfSize.yx : halfSize;
        // 折叠系：x 指向形状内部（越靠端头越负）、y 朝外为正
        float2 q = float2(hs.x - capR - abs(ps.x), abs(ps.y));
        float2 ln;
        float sd = capsuleEndSdP(q, capR, capEdge, capBez, capA, ln);
        // 两个轴相对 `p` 的朝向相反：x 是折反的（∂q.x/∂p.x = -sign），y 是折正的，
        // 所以 x 要翻、y 不翻。写反了端头整片背光，高光会跳到光源的对角。
        float2 n = float2(ps.x < 0.0 ? ln.x : -ln.x, ps.y < 0.0 ? -ln.y : ln.y);
        nrm = vert ? n.yx : n;
        return sd;
    }
    float2 ab = halfSize - abs(p);
    if (ab.x > ext.x + reach) {
        nrm = float2(0.0, p.y < 0.0 ? -1.0 : 1.0);
        return -ab.y;
    }
    if (ab.y > ext.y + reach) {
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

/**
 * 融球（metaball）：自身形状、水滴链与邻居玻璃的 SDF 做 smooth-min 并集。
 *
 * `glassMelt` 是经典多项式 smooth-min：两场距离相等处最多外鼓 `k / 4`，间隙小于 `k` 时成桥。
 * 并集场直接喂给倒角带、法线、折射与方向光，所以桥面高光是连续的，不是两块玻璃拼在一起。
 *
 * 邻居用和它自己完全同一套 G2 几何参数（uNearA..G 每组 28 个 float），不用圆角矩形近似：
 * 近似会让两块玻璃各自算出的并集场差一两个像素，桥面分界带里透出颜色缝。
 * 邻居的 G2 场只在它真能影响并集的像素上求值（先用便宜的 round-box 场做早退判断）。
 * 所有数组都摊平成一维 uniform：两端 RuntimeShader 的按名灌参都不支持数组元素名。
 */
internal fun buildGlassMeltShader(maxNeighbors: Int): String {
    require(maxNeighbors in 1..4)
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
        appendLine("uniform float  uMeltFade;")
        appendLine("uniform float  uMeltBleed;")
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
        append(
            """
// 经典 smooth-min。k 是桥的软度：越大融合越早、颈部越粗；两场距离相等处最多外鼓 k/4。
float glassMelt(float a, float b, float k) {
    float h = clamp(0.5 + 0.5 * (a - b) / k, 0.0, 1.0);
    return mix(a, b, h) - k * h * (1.0 - h);
}

float glassRoundBox(float2 p, float2 halfSize, float radius) {
    float r = min(max(radius, 0.0), min(halfSize.x, halfSize.y));
    float2 q = abs(p) - halfSize + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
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

// 水滴到点 p 的局部系距离与梯度：uDropR.xy 不等时是椭圆，相等时退化成圆。
float glassDropSd(float2 p, float4 drop, float4 radii, out float2 nrm) {
    float2 r = max(radii.xy, float2(1e-3));
    float2 q = p - drop.xy;
    nrm = normalize(q / (r * r) + float2(1e-5));
    return (length(q / r) - 1.0) * min(r.x, r.y);
}

// 自身形状 + 水滴链：水滴逐颗融进主体与前面那颗，出来时是一串，断开时是一颗颗圆球。
float glassMeltSelf(float2 p, float2 halfSize, float reach, out float2 nrm) {
    float sd = glassSd(p, halfSize, reach, nrm);
    if (uDropCount > 0.5) {
        float2 n;
        float2 nd;
        float d = glassDropSd(p, uDrop0, uDropR0, nd);
        sd = glassMeltStep(d, nd, sd, nrm, max(uDrop0.w, 1e-3), n);
        nrm = n;
    }
    if (uDropCount > 1.5) {
        float2 n;
        float2 nd;
        float d = glassDropSd(p, uDrop1, uDropR1, nd);
        sd = glassMeltStep(d, nd, sd, nrm, max(uDrop1.w, 1e-3), n);
        nrm = n;
    }
    if (uDropCount > 2.5) {
        float2 n;
        float2 nd;
        float d = glassDropSd(p, uDrop2, uDropR2, nd);
        sd = glassMeltStep(d, nd, sd, nrm, max(uDrop2.w, 1e-3), n);
        nrm = n;
    }
    if (uDropCount > 3.5) {
        float2 n;
        float2 nd;
        float d = glassDropSd(p, uDrop3, uDropR3, nd);
        sd = glassMeltStep(d, nd, sd, nrm, max(uDrop3.w, 1e-3), n);
        nrm = n;
    }
    return sd;
}

// 融球归属权重：对数距离差 → softmax 权重。
float glassMeltOwnership(float diff, float k) {
    float tau = clamp(0.39 * k, 3.6, 10.0);
    return exp(clamp(diff / tau, -8.0, 8.0));
}

float glassMeltLightOwnership(float diff, float k) {
    float tau = clamp(0.75 * k, 18.0, 36.0);
    return exp(clamp(diff / tau, -8.0, 8.0));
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
        appendLine("    bool lightsActive = $lightSum > 0.0001;")
        for (i in 0 until maxNeighbors) {
            appendLine("    if (uMeltCount > ${i}.5) {")
            appendLine("        float k = max(uMeltShape$i.y, 1e-3);")
            appendLine("        float rough = glassRoundBox(P - uMeltBox$i.xy, uMeltBox$i.zw * max(abs(uMeltXform$i.xy), float2(1e-3)) + 1.0, 0.0);")
            appendLine("        bool nearField = rough - sdW < max(k, uMeltFade) + 12.0;")
            appendLine("        float2 lightDelta = p - uLightA$i.xy;")
            appendLine("        bool lightNear = lightsActive && uLightA$i.w > 0.0001 && uLightA$i.z > 0.0001 &&")
            appendLine("            dot(lightDelta, lightDelta) < uLightA$i.z * uLightA$i.z;")
            appendLine("        if (nearField || lightNear) {")
            appendLine("            float2 nn = float2(0.0); float2 n = float2(0.0);")
            appendLine("            float d = glassNeighborSd(P, uMeltBox$i, uMeltShape$i, uMeltXform$i,")
            appendLine("                uNearA$i, uNearB$i, uNearC$i, uNearD$i, uNearE$i, uNearF$i, uNearG$i, reach, nn);")
            appendLine("            float diff = selfSd - d;")
            appendLine("            if (lightsActive) lw$i = glassMeltLightOwnership(diff, k);")
            appendLine("            if (nearField) {")
            appendLine("                w$i = glassMeltOwnership(diff, k);")
            appendLine("                nearSide.${comps[i]} = diff;")
            appendLine("                sdW = glassMeltStep(d, nn, sdW, nW, k, n);")
            appendLine("                nW = n;")
            appendLine("            }")
            appendLine("        } else if (lightsActive) {")
            appendLine("            lw$i = glassMeltLightOwnership(selfSd - rough, k);")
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
// 单个邻居的分界系数（root 像素系）：有缓存距离时直接复用，否则先做 round-box 早退。
float glassCoverTerm(float2 P, float selfSdW, float4 box, float4 shape, float4 xf,
        float4 ga, float4 gb, float4 gc, float4 gd, float4 ge, float4 gf, float4 gg,
        float fade, float reach, float baseAlpha, float cachedSide) {
    float side;
    if (cachedSide < 1e29) {
        side = cachedSide;
    } else {
        float rough = glassRoundBox(P - box.xy, box.zw * max(abs(xf.xy), float2(1e-3)), shape.x);
        float approx = selfSdW - rough;
        float band = fade + 12.0;
        if (approx > band) return 0.0;
        if (approx < -band) return 1.0;
        float2 nn;
        float d = glassNeighborSd(P, box, shape, xf, ga, gb, gc, gd, ge, gf, gg, reach, nn);
        side = selfSdW - d;
    }
    if (shape.z > 0.5) {
        float cN = smoothstep(-fade, fade, side);
        return clamp((1.0 - cN) / max(1.0 - baseAlpha * cN, 1e-5), 0.0, 1.0);
    }
    return 1.0 - smoothstep(-fade, fade, side);
}

float glassMeltCover(float2 p, float reach, float baseAlpha, float selfSdW, float4 nearSide) {
    float2 S = max(abs(uSelfXform.xy), float2(1e-3));
    float2 P = p * S;
    float cover = 1.0;
"""
        )
        for (i in 0 until maxNeighbors) {
            appendLine("    if (uMeltCount > ${i}.5) {")
            appendLine("        cover *= glassCoverTerm(P, selfSdW, uMeltBox$i, uMeltShape$i, uMeltXform$i,")
            appendLine("            uNearA$i, uNearB$i, uNearC$i, uNearD$i, uNearE$i, uNearF$i, uNearG$i, uMeltFade, reach, baseAlpha,")
            appendLine("            nearSide.${comps[i]});")
            appendLine("    }")
        }
        appendLine("    return cover;")
        appendLine("}")
    }
}

/** 通用四邻居超集；运行时可按实际邻居数用 [buildGlassMeltShader] 取更小的专用版本。 */
internal val GLASS_MELT: String = buildGlassMeltShader(4)
/** 液态玻璃折射位移场：沿外法线向内采样 */
internal val GLASS_LIQUID = """
uniform float4 uLiquid0;
uniform float4 uLiquid1;

float liquidCircleMap(float t) {
    t = clamp(t, 0.0, 1.0);
    return 1.0 - sqrt(max(1.0 - t * t, 0.0));
}

// 柔光的 inner 是硬切：从 x ≈ uLiquid1.y 起方向光与反射整段消失。
// 液态档把这两项在到达边界前收干净，否则折射带内侧会出现一条「折射突然消失」的直边。
float liquidEdgeGate(float x) {
    if (uLiquid0.x <= 0.5) { return 1.0; }
    return 1.0 - smoothstep(uLiquid1.y * 0.45, uLiquid1.y, x);
}

// 位移为负 = 往形状内部采样：边缘的内容被「压」进来，形成凸透镜的挤压感。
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
