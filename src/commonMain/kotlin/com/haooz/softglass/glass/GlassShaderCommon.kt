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
internal val GLASS_MELT = """
uniform float  uMeltCount;
uniform float4 uMeltBox0;
uniform float4 uMeltBox1;
uniform float4 uMeltBox2;
uniform float4 uMeltBox3;
uniform float4 uMeltShape0;
uniform float4 uMeltShape1;
uniform float4 uMeltShape2;
uniform float4 uMeltShape3;
// 本节点视觉缩放 (sx, sy, distScale, 0)：按压缩放 / 拖拽拉伸时 G2 并集场统一在 root 像素系里算
uniform float4 uSelfXform;
// 每个邻居的绝对视觉缩放 (sx, sy, distScale, 0)
uniform float4 uMeltXform0;
uniform float4 uMeltXform1;
uniform float4 uMeltXform2;
uniform float4 uMeltXform3;
// 邻居的 G2 几何（A..G 各 28 个 float，布局见 packNeighborGeometry）
uniform float4 uNearA0;
uniform float4 uNearA1;
uniform float4 uNearA2;
uniform float4 uNearA3;
uniform float4 uNearB0;
uniform float4 uNearB1;
uniform float4 uNearB2;
uniform float4 uNearB3;
uniform float4 uNearC0;
uniform float4 uNearC1;
uniform float4 uNearC2;
uniform float4 uNearC3;
uniform float4 uNearD0;
uniform float4 uNearD1;
uniform float4 uNearD2;
uniform float4 uNearD3;
uniform float4 uNearE0;
uniform float4 uNearE1;
uniform float4 uNearE2;
uniform float4 uNearE3;
uniform float4 uNearF0;
uniform float4 uNearF1;
uniform float4 uNearF2;
uniform float4 uNearF3;
uniform float4 uNearG0;
uniform float4 uNearG1;
uniform float4 uNearG2;
uniform float4 uNearG3;
uniform float  uDropCount;
uniform float4 uDrop0;
uniform float4 uDrop1;
uniform float4 uDrop2;
uniform float4 uDrop3;
// xy = 局部系横向 / 纵向半径；用来在主体非等比拉伸时保持水滴屏幕形状为正圆。
uniform float4 uDropR0;
uniform float4 uDropR1;
uniform float4 uDropR2;
uniform float4 uDropR3;
uniform float  uMeltFade;
uniform float  uMeltBleed;
// 邻居材质外观（每颗 7 个 vec4），按并集场归属权重逐像素混合
uniform float4 uAppA0;
uniform float4 uAppA1;
uniform float4 uAppA2;
uniform float4 uAppA3;
uniform float4 uAppB0;
uniform float4 uAppB1;
uniform float4 uAppB2;
uniform float4 uAppB3;
uniform float4 uAppC0;
uniform float4 uAppC1;
uniform float4 uAppC2;
uniform float4 uAppC3;
uniform float4 uAppD0;
uniform float4 uAppD1;
uniform float4 uAppD2;
uniform float4 uAppD3;
uniform float4 uAppE0;
uniform float4 uAppE1;
uniform float4 uAppE2;
uniform float4 uAppE3;
uniform float4 uAppL0;
uniform float4 uAppL1;
uniform float4 uAppL2;
uniform float4 uAppL3;
uniform float4 uAppG0;
uniform float4 uAppG1;
uniform float4 uAppG2;
uniform float4 uAppG3;
uniform float4 uSelfLightA;
uniform float4 uSelfLightB;
uniform float4 uLightA0;
uniform float4 uLightA1;
uniform float4 uLightA2;
uniform float4 uLightA3;
uniform float4 uLightB0;
uniform float4 uLightB1;
uniform float4 uLightB2;
uniform float4 uLightB3;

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
// 下限给刚接触时的柔和收尾；上限防止 k 变大后过渡带铺到半个桥面，看起来像宽色带。
float glassMeltOwnership(float diff, float k) {
    float tau = clamp(0.39 * k, 3.6, 10.0);
    return exp(clamp(diff / tau, -8.0, 8.0));
}

// 高光单独用更宽的归属刻度：颜色可以较快交棒，按压光源却要跨过边界缓慢淡出，
// 否则窄权重会在分界处把高光压成一道硬边。
float glassMeltLightOwnership(float diff, float k) {
    float tau = clamp(0.75 * k, 18.0, 36.0);
    return exp(clamp(diff / tau, -8.0, 8.0));
}

// 自身（含水滴，局部系）转成 root 像素系的场与梯度。
float glassMeltSelfW(float2 p, float2 halfSize, float2 S, float D, float reach, out float2 nrm) {
    float2 nl;
    float sd = glassMeltSelf(p, halfSize, reach, nl);
    // 保持原始梯度长度（鞍点处趋近 0），只做坐标轴缩放；长度上限 1 防数值放大
    float m = min(length(nl), 1.0);
    nrm = normalize(nl / max(abs(S), float2(1e-3)) + float2(1e-6)) * m;
    return sd * D;
}

// 自身 + 最多 4 块靠近的邻居玻璃，全部融成一个身体。
// 并集统一在 root 像素系里做（两层的 sd / k / 分界都同单位），最后换算回本节点局部系。
float glassMeltField(float2 p, float2 halfSize, float reach, out float2 nrm, out float4 aw,
        out float selfSdOut, out float4 nearSide, out float lightWs, out float4 lightAw) {
    float2 S = max(abs(uSelfXform.xy), float2(1e-3));
    float D = max(uSelfXform.z, 1e-3);
    float2 P = p * S;
    float2 nW;
    float selfSd = glassMeltSelfW(p, halfSize, S, D, reach / D, nW);
    selfSdOut = selfSd;
    nearSide = float4(1e30);
    float sdW = selfSd;
    float w0 = 0.0;
    float w1 = 0.0;
    float w2 = 0.0;
    float w3 = 0.0;
    float lw0 = 0.0;
    float lw1 = 0.0;
    float lw2 = 0.0;
    float lw3 = 0.0;
    bool lightsActive = uSelfLightA.w + uLightA0.w + uLightA1.w + uLightA2.w + uLightA3.w > 0.0001;
    if (uMeltCount > 0.5) {
        float k = max(uMeltShape0.y, 1e-3);
        float rough = glassRoundBox(P - uMeltBox0.xy, uMeltBox0.zw * max(abs(uMeltXform0.xy), float2(1e-3)) + 1.0, 0.0);
        bool nearField = rough - sdW < k + 12.0;
        if (nearField || lightsActive) {
            float2 nn = float2(0.0); float2 n = float2(0.0);
            float d = glassNeighborSd(P, uMeltBox0, uMeltShape0, uMeltXform0,
                uNearA0, uNearB0, uNearC0, uNearD0, uNearE0, uNearF0, uNearG0, reach, nn);
            float diff = selfSd - d;
            if (lightsActive) lw0 = glassMeltLightOwnership(diff, k);
            if (nearField) {
                w0 = glassMeltOwnership(diff, k);
                nearSide.x = diff;
                sdW = glassMeltStep(d, nn, sdW, nW, k, n);
                nW = n;
            }
        }
    }
    if (uMeltCount > 1.5) {
        float k = max(uMeltShape1.y, 1e-3);
        float rough = glassRoundBox(P - uMeltBox1.xy, uMeltBox1.zw * max(abs(uMeltXform1.xy), float2(1e-3)) + 1.0, 0.0);
        bool nearField = rough - sdW < k + 12.0;
        if (nearField || lightsActive) {
            float2 nn = float2(0.0); float2 n = float2(0.0);
            float d = glassNeighborSd(P, uMeltBox1, uMeltShape1, uMeltXform1,
                uNearA1, uNearB1, uNearC1, uNearD1, uNearE1, uNearF1, uNearG1, reach, nn);
            float diff = selfSd - d;
            if (lightsActive) lw1 = glassMeltLightOwnership(diff, k);
            if (nearField) {
                w1 = glassMeltOwnership(diff, k);
                nearSide.y = diff;
                sdW = glassMeltStep(d, nn, sdW, nW, k, n);
                nW = n;
            }
        }
    }
    if (uMeltCount > 2.5) {
        float k = max(uMeltShape2.y, 1e-3);
        float rough = glassRoundBox(P - uMeltBox2.xy, uMeltBox2.zw * max(abs(uMeltXform2.xy), float2(1e-3)) + 1.0, 0.0);
        bool nearField = rough - sdW < k + 12.0;
        if (nearField || lightsActive) {
            float2 nn = float2(0.0); float2 n = float2(0.0);
            float d = glassNeighborSd(P, uMeltBox2, uMeltShape2, uMeltXform2,
                uNearA2, uNearB2, uNearC2, uNearD2, uNearE2, uNearF2, uNearG2, reach, nn);
            float diff = selfSd - d;
            if (lightsActive) lw2 = glassMeltLightOwnership(diff, k);
            if (nearField) {
                w2 = glassMeltOwnership(diff, k);
                nearSide.z = diff;
                sdW = glassMeltStep(d, nn, sdW, nW, k, n);
                nW = n;
            }
        }
    }
    if (uMeltCount > 3.5) {
        float k = max(uMeltShape3.y, 1e-3);
        float rough = glassRoundBox(P - uMeltBox3.xy, uMeltBox3.zw * max(abs(uMeltXform3.xy), float2(1e-3)) + 1.0, 0.0);
        bool nearField = rough - sdW < k + 12.0;
        if (nearField || lightsActive) {
            float2 nn = float2(0.0); float2 n = float2(0.0);
            float d = glassNeighborSd(P, uMeltBox3, uMeltShape3, uMeltXform3,
                uNearA3, uNearB3, uNearC3, uNearD3, uNearE3, uNearF3, uNearG3, reach, nn);
            float diff = selfSd - d;
            if (lightsActive) lw3 = glassMeltLightOwnership(diff, k);
            if (nearField) {
                w3 = glassMeltOwnership(diff, k);
                nearSide.w = diff;
                sdW = glassMeltStep(d, nn, sdW, nW, k, n);
                nW = n;
            }
        }
    }
    float sw = 1.0 + w0 + w1 + w2 + w3;
    aw = float4(w0, w1, w2, w3) / max(sw, 1e-5);
    float lsw = 1.0 + lw0 + lw1 + lw2 + lw3;
    lightWs = 1.0 / max(lsw, 1e-5);
    lightAw = float4(lw0, lw1, lw2, lw3) / max(lsw, 1e-5);
    nrm = nW * S / D;
    return sdW / D;
}

// 单个邻居的分界系数（root 像素系）：先用 round-box 场粗判，只有分界带里才解邻居的精确 G2 场。
float glassCoverTerm(float2 P, float selfSdW, float4 box, float4 shape, float4 xf,
        float4 ga, float4 gb, float4 gc, float4 gd, float4 ge, float4 gf, float4 gg,
        float fade, float reach, float baseAlpha, float cachedSide) {
    float rough = glassRoundBox(P - box.xy, box.zw * max(abs(xf.xy), float2(1e-3)), shape.x);
    float approx = selfSdW - rough;
    float band = fade + 12.0;
    if (approx > band) return 0.0;
    if (approx < -band) return 1.0;
    float side;
    if (cachedSide < 1e29) {
        side = cachedSide;
    } else {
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
    if (uMeltCount > 0.5) {
        cover *= glassCoverTerm(P, selfSdW, uMeltBox0, uMeltShape0, uMeltXform0,
            uNearA0, uNearB0, uNearC0, uNearD0, uNearE0, uNearF0, uNearG0, uMeltFade, reach, baseAlpha,
            nearSide.x);
    }
    if (uMeltCount > 1.5) {
        cover *= glassCoverTerm(P, selfSdW, uMeltBox1, uMeltShape1, uMeltXform1,
            uNearA1, uNearB1, uNearC1, uNearD1, uNearE1, uNearF1, uNearG1, uMeltFade, reach, baseAlpha,
            nearSide.y);
    }
    if (uMeltCount > 2.5) {
        cover *= glassCoverTerm(P, selfSdW, uMeltBox2, uMeltShape2, uMeltXform2,
            uNearA2, uNearB2, uNearC2, uNearD2, uNearE2, uNearF2, uNearG2, uMeltFade, reach, baseAlpha,
            nearSide.z);
    }
    if (uMeltCount > 3.5) {
        cover *= glassCoverTerm(P, selfSdW, uMeltBox3, uMeltShape3, uMeltXform3,
            uNearA3, uNearB3, uNearC3, uNearD3, uNearE3, uNearF3, uNearG3, uMeltFade, reach, baseAlpha,
            nearSide.w);
    }
    return cover;
}
"""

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
