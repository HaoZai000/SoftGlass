package com.haooz.softglass.melt

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import com.haooz.softglass.shape.Continuity
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

/** 实色表面沿用原始 G2 轮廓，只在相向的两条边之间补一条矢量连接。 */
internal class SolidMeltPath {
    val path = Path()
    var start = Offset.Zero
        private set
    var end = Offset.Zero
        private set

    /** 一像素过渡带的半宽，换算成渐变色标的比例。 */
    var fade = 0f
        private set
    var overlap = false
        private set
    private var origin = Offset.Zero
    private var normal = Offset.Zero
    private var distance = 0f
    private var ra = 0f
    private var rb = 0f

    // 始终以先绘制的一方为原点求交，再分别换算到自身局部坐标，避免从相反方向拟合出两条分界线。
    fun buildNeighbor(
        center: Offset, self: MeltRect, n: GlassMeltNeighbor,
        split: Boolean = false, opaqueBase: Boolean = false,
    ): Boolean {
        val delta = Offset(n.centerX, n.centerY)
        val hx = n.halfWidth * n.scaleX
        val hy = n.halfHeight * n.scaleY
        val rx = n.cornerRadius * n.scaleX
        val ry = n.cornerRadius * n.scaleY
        val selfRx = self.radius * self.sx
        val selfRy = self.radius * self.sy
        val bias = if (split) {
            val area = self.localHx * self.localHy
            val other = n.halfWidth * n.halfHeight
            val relative = (area - other) / max(area, other)
            sign(relative) * GlassMeltMath.smooth(0f, 0.5f, abs(relative))
        } else 0f
        return if (n.above) {
            build(
                Offset.Zero, self.hx, self.hy, selfRx, delta, hx, hy, rx, n.softness,
                split, self.sx, self.sy, selfRy, ry, n.engagement, center, opaqueBase = opaqueBase, sizeBias = bias,
            )
        } else {
            build(
                Offset.Zero, hx, hy, rx, -delta, self.hx, self.hy, selfRx, n.softness,
                split, self.sx, self.sy, ry, selfRy, n.engagement, center, reversed = true, opaqueBase = opaqueBase, sizeBias = -bias,
            )
        }
    }

    /**
     * 圆角矩形的直边对应一条圆心轨道。先取两条轨道的最近点，确定连接方向和重叠区间。
     */
    private fun build(
        a: Offset, halfAx: Float, halfAy: Float, radiusA: Float,
        b: Offset, halfBx: Float, halfBy: Float, radiusB: Float,
        softness: Float,
        split: Boolean = false,
        scaleX: Float = 1f,
        scaleY: Float = 1f,
        radiusAY: Float = radiusA,
        radiusBY: Float = radiusB,
        engagement: Float = 0f,
        outputCenter: Offset = a,
        reversed: Boolean = false,
        opaqueBase: Boolean = false,
        sizeBias: Float = 0f,
    ): Boolean {
        path.rewind()
        overlap = false
        if (softness <= 0f || !softness.isFinite()) return false
        val rxA = radiusA.coerceIn(0f, halfAx)
        val rxB = radiusB.coerceIn(0f, halfBx)
        val ryA = radiusAY.coerceIn(0f, halfAy)
        val ryB = radiusBY.coerceIn(0f, halfBy)
        val ax = halfAx - rxA
        val ay = halfAy - ryA
        val bx = halfBx - rxB
        val by = halfBy - ryB
        val delta = b - a
        val dx = (abs(delta.x) - (ax + bx)).coerceAtLeast(0f) * sign(delta.x)
        val dy = (abs(delta.y) - (ay + by)).coerceAtLeast(0f) * sign(delta.y)
        distance = sqrt(dx * dx + dy * dy)
        if (!distance.isFinite()) return false
        if (distance <= 0.001f) {
            // 两条直边穿过对方时保留有向距离，沿原来的相交方向延续轮廓。
            if (delta == Offset.Zero) return false
            val horizontal = delta.x != 0f &&
                (delta.y == 0f || abs(delta.x) - (halfAx + halfBx) >= abs(delta.y) - (halfAy + halfBy))
            normal = if (horizontal) Offset(sign(delta.x), 0f) else Offset(0f, sign(delta.y))
            distance = if (horizontal) abs(delta.x) - (ax + bx) else abs(delta.y) - (ay + by)
        } else {
            normal = Offset(dx / distance, dy / distance)
        }
        origin = a + Offset(sign(normal.x) * ax, sign(normal.y) * ay)
        ra = rxA
        rb = rxB
        val stretched = rxA != ryA || rxB != ryB
        if (stretched && !fitEllipses(normal * distance, rxA, ryA, rxB, ryB)) return false
        val gap = distance - (ra + rb)
        val strength = if (gap > 0f && engagement > 0f) neckStrength(gap, softness, engagement) else softness
        if (gap >= strength) return false
        val tangent = Offset(-normal.y, normal.x)
        val spanA = if (normal.y == 0f) ay else if (normal.x == 0f) ax else 0f
        val spanB = if (normal.y == 0f) by else if (normal.x == 0f) bx else 0f
        val shift = if (dx == 0f || dy == 0f) delta.x * tangent.x + delta.y * tangent.y else 0f
        // 外扩不能穿过控件另一端。两个圆心轨道都有直边时按可用长度收窄。
        val depthA = if (normal.y == 0f) ax else if (normal.x == 0f) ay else 0f
        val depthB = if (normal.y == 0f) bx else if (normal.x == 0f) by else 0f
        val diagonal = dx != 0f && dy != 0f && distance > 0f && ax + ay + bx + by > 0f
        val insideA = spanA >= spanB + abs(shift) && depthB == 0f && !diagonal
        val insideB = spanB >= spanA + abs(shift) && depthA == 0f && !diagonal
        var k = if (depthA > 0f && depthB > 0f) {
            val limit = min(distance + depthA * 2f - rb, distance + depthB * 2f - ra)
            min(strength, max(max(0f, 2f * gap), limit))
        } else strength
        if (gap < 0f && engagement > 0f) {
            if (insideA) k = min(k, 2f * (distance + rb - ra))
            if (insideB) k = min(k, 2f * (distance + ra - rb))
        }
        k = max(k, 0f)
        val separated = 2f * gap > k
        val cut = if (separated) 0.5f * (1f - sqrt(2f * gap / k - 1f)) else 0.5f
        // 两条平行直边的等距线是一整段，临界点会同时断开。让颈部向重叠段的中点收拢，
        // 端点仍沿原始轮廓相切。圆对圆、圆对直边没有重叠段。
        val shared = min(spanA, shift + spanB) - max(-spanA, shift - spanB)
        val pinch = if (gap > 0f && shared > 0f && engagement > 0f) {
            shared * 0.5f * GlassMeltMath.smooth(0.35f, 1f, 2f * gap / k)
        } else 0f

        // 在 smooth-min 的零等值线上，两侧距离恰好是 k·t² 和 k·(1-t)²。
        // 求两条外扩轮廓的交点即可还原颈部，不需要逐像素跑距离场。
        fun contact(t: Float, side: Float): Offset {
            val da = k * t * t
            val db = k * (1f - t) * (1f - t)
            var q = if (diagonal) {
                // 两条圆心轨道错开时，颈部的一端可能仍落在直边上。两端独立选取弧段。
                val sx = sign(dx)
                val sy = sign(dy)
                val d = normal * distance
                if (side * sx * sy < 0f) {
                    val p = cornerContact(abs(d.x), abs(d.y), 2f * ay, 2f * bx, ra + da, rb + db)
                    origin + Offset(sx * p.x, sy * p.y)
                } else {
                    val p = cornerContact(abs(d.y), abs(d.x), 2f * ax, 2f * by, ra + da, rb + db)
                    origin + Offset(sx * p.y, sy * p.x)
                }
            } else {
                point(tangent * side, spanA, spanB + side * shift, ra + da, rb + db, depthA > 0f, depthB > 0f)
            }
            if (stretched) {
                val sideA = a + project(q - a, ax, ay, rxA, ryA, da)
                val sideB = b + project(q - b, bx, by, rxB, ryB, db)
                q = sideA + (sideB - sideA) * (t * t * (3f - 2f * t))
            }
            if (pinch > 0f && cut > 0f) {
                val u = min(t, 1f - t) / cut
                val f = u * (2f - u)
                q -= tangent * (side * pinch * f * f)
            }
            // 大软度或深度重叠时两段弧可能互相包含，交点仍须同时落在两个外扩框内。
            val left = max(a.x - halfAx - da, b.x - halfBx - db)
            val right = min(a.x + halfAx + da, b.x + halfBx + db)
            val top = max(a.y - halfAy - da, b.y - halfBy - db)
            val bottom = min(a.y + halfAy + da, b.y + halfBy + db)
            return Offset(max(left, min(right, q.x)), max(top, min(bottom, q.y)))
        }

        val anchor = if (reversed) b else a
        fun local(v: Offset) = outputCenter + Offset((v.x - anchor.x) / scaleX, (v.y - anchor.y) / scaleY)
        if (split) {
            // 从对称分色连续过渡到底面边缘分色。面积交叉时不能直接交换两端的颜色。
            val weight = abs(sizeBias)
            val middle = origin + normal * (ra + gap * 0.5f)
            var mid = middle
            var axis = normal
            val width = max(0.5f, min(strength * 0.32f, min(ra, rb) * 0.4f))
            var spread = max(max(0.5f, gap * 0.5f), min(strength * 0.25f, min(ra, rb) * 0.5f))
            if (weight < 1f && !separated && (diagonal || spanA != spanB || shift != 0f || ra != rb)) {
                val upper = contact(0.5f, 1f)
                val lower = contact(0.5f, -1f)
                val line = upper - lower
                val length = line.getDistance()
                if (length > 0.001f) {
                    mid = (upper + lower) * 0.5f
                    axis = Offset(line.y, -line.x) / length
                }
            }
            val offset = max(0f, width - gap * 0.5f) * sizeBias
            if (weight > 0f) {
                mid += (middle - mid) * weight + normal * offset
                val blend = axis + (normal - axis) * weight
                axis = if (blend.getDistanceSquared() < 0.000001f) normal else blend / blend.getDistance()
                spread += (width - spread) * weight
            }
            overlap = if (opaqueBase) gap < 0f else (
                gap < 0f && (ax + ay + bx + by > 0f || ra != rb || stretched) ||
                    !separated && abs(offset) > gap * 0.5f
            )
            // 按法向量投影，非等比缩放下两层的渐变仍能对齐。
            setRamp(local(mid), if (reversed) -axis else axis, spread, scaleX, scaleY)
        }

        fun emit(t: Float, side: Float, first: Boolean) {
            val p = local(contact(t, side))
            if (first) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
        }
        fun contour(from: Float, to: Float) {
            val steps = ceil((to - from) * (8f * sqrt(strength)).coerceIn(16f, 72f)).toInt().coerceAtLeast(4)
            for (i in 0..steps) emit(from + (to - from) * (i.toFloat() / steps), 1f, i == 0)
            for (i in steps downTo 0) emit(from + (to - from) * (i.toFloat() / steps), -1f, false)
            path.close()
        }

        if (k == 0f) return false
        if (separated) {
            // 颈部已断开，两侧仍有一段逐渐收回的外鼓。
            if (!split || opaqueBase || !reversed) contour(0f, cut)
            if (!split || opaqueBase || reversed) contour(1f - cut, 1f)
        } else {
            // 较短的圆心轨道完全落在另一条的跨度内时，两条外扩轮廓会提前内切。
            // 越过内切点继续画会沿短边折返，在刚露出的胶囊中央留下方形缺口。
            val from = if (insideB) {
                ((rb + k - ra - distance) / (2f * k)).coerceIn(0f, 1f)
            } else 0f
            val to = if (insideA) {
                ((distance + rb + k - ra) / (2f * k)).coerceIn(0f, 1f)
            } else 1f
            if (from >= to) return false
            contour(from, to)
        }
        return true
    }

    // 按变换后的真实间隙收放。断开前令 k - 2·gap 平滑趋零，断开后令两侧各外鼓
    // gap × progress / 2，反解所需软度。布局阈值仍是上限，避免在组外残留。
    private fun neckStrength(gap: Float, softness: Float, engagement: Float): Float {
        val reach = softness * 0.5f / engagement
        if (gap >= reach) return 0f
        val ratio = gap / reach
        fun bulge(progress: Float) = gap * (1f + sqrt(progress * (2f - progress)))
        val visual = if (ratio > 0.89f) {
            bulge(1f - GlassMeltMath.smooth(0.89f, 1f, ratio))
        } else {
            2f * (reach - (reach - gap) * GlassMeltMath.smooth(0.65f, 0.89f, ratio))
        }
        return if (engagement == 1f) visual else min(visual, max(softness, bulge(engagement)))
    }

    private fun setRamp(localMid: Offset, axis: Offset, width: Float, sx: Float, sy: Float) {
        val direction = Offset(axis.x * sx, axis.y * sy)
        val ramp = direction * (width / direction.getDistanceSquared())
        fade = min(0.25f, 0.25f / width)
        start = localMid - ramp
        end = localMid + ramp
    }

    fun mergeNeighbor(fill: Path, center: Offset, self: MeltRect, n: GlassMeltNeighbor, opaqueBase: Boolean) {
        if (!path.isEmpty) mergeInto(fill)
        if (!overlap) return
        // 底面已有完整填充，只保留接缝处一像素的抗锯齿重叠，避免覆盖其内容。
        // 双侧分色的重叠区则要补足另一侧的真实轮廓。
        val inset = if (opaqueBase) min(1f, min(n.halfWidth * n.scaleX, n.halfHeight * n.scaleY) * 0.5f) else 0f
        val sx = (n.scaleX - inset / n.halfWidth) / self.sx
        val sy = (n.scaleY - inset / n.halfHeight) / self.sy
        path.rewind()
        path.addOutline(n.solidOutline())
        if (sx != 1f || sy != 1f) path.transform(Matrix().apply { scale(sx, sy) })
        path.translate(center + Offset(n.centerX / self.sx - n.halfWidth * sx, n.centerY / self.sy - n.halfHeight * sy))
        if (opaqueBase) fill.op(fill, path, PathOperation.Difference) else mergeInto(fill)
    }

    fun mergeInto(fill: Path) {
        fill.op(fill, path, PathOperation.Union)
    }

    // 主体缩放时水滴会反向拉伸。阴影和实色层按相同的两个半轴恢复椭圆。
    fun buildDrop(center: Offset, radius: Float, previous: GlassDrop?, drop: GlassDrop): Boolean {
        val a = if (previous == null) center else center + Offset(previous.x, previous.y)
        return build(
            a, previous?.radiusX ?: center.x, previous?.radiusY ?: center.y, previous?.radiusX ?: radius,
            center + Offset(drop.x, drop.y), drop.radiusX, drop.radiusY, drop.radiusX, drop.softness,
            radiusAY = previous?.radiusY ?: radius, radiusBY = drop.radiusY,
        )
    }

    // 非等比拉伸时，沿两侧的共同法向取密切圆。用切向误差校正法向，水平或垂直相接只算一次。
    private fun fitEllipses(axis: Offset, ax: Float, ay: Float, bx: Float, by: Float): Boolean {
        fun contact(rx: Float, ry: Float, h: Float) =
            if (h == 0f) Offset.Zero else Offset(rx * rx * normal.x / h, ry * ry * normal.y / h)
        fun curvature(rx: Float, ry: Float, h: Float): Float {
            if (h == 0f) return 0f
            val q = rx * ry / h
            return q * q / h
        }
        for (i in 0..3) {
            val ha = Offset(ax * normal.x, ay * normal.y).getDistance()
            val hb = Offset(bx * normal.x, by * normal.y).getDistance()
            val touch = contact(ax, ay, ha)
            val gap = axis - (touch + contact(bx, by, hb))
            ra = curvature(ax, ay, ha)
            rb = curvature(bx, by, hb)
            distance = ra + rb + normal.x * gap.x + normal.y * gap.y
            if (!distance.isFinite()) return false
            val error = normal.x * gap.y - normal.y * gap.x
            if (i == 3 || abs(error) < 0.001f) {
                origin += touch - normal * ra
                return true
            }
            if (distance <= 0.001f) return false
            val next = normal + Offset(-normal.y, normal.x) * (error / distance)
            normal = next / next.getDistance()
        }
        return false
    }

    // 密切圆只在接触点附近精确，两头需投影回实际椭圆，避免连接处出现尖角。
    private fun project(q: Offset, ax: Float, ay: Float, rx: Float, ry: Float, dr: Float): Offset {
        if (rx == ry) return q
        val v = q - Offset(q.x.coerceIn(-ax, ax), q.y.coerceIn(-ay, ay))
        if (v == Offset.Zero) return q
        val len = Offset(v.x / (rx + dr), v.y / (ry + dr)).getDistance()
        return q + v * (1f / len - 1f)
    }

    /**
     * 在朝右上方的局部坐标中，A 的右直边向上延伸 height，B 的上直边向右延伸 width。
     * 先求圆和直边（含两直边）的交点。越过直边另一端时，改用那一端的圆心求交。
     */
    private fun cornerContact(dx: Float, dy: Float, height: Float, width: Float, a: Float, b: Float): Offset {
        var top = 0f
        var right = dx
        if (height > 0f && b >= dy) {
            val x = a - a.coerceIn(dx, dx + width)
            val y = dy - sqrt(max(0f, b * b - x * x))
            if (y <= 0f) {
                if (y >= -height) return Offset(a, y)
                top = -height
            }
        }
        if (width > 0f && a >= dx) {
            val edge = dy - b
            val y = edge - edge.coerceIn(-height, 0f)
            val x = sqrt(max(0f, a * a - y * y))
            if (x >= dx) {
                if (x <= dx + width) return Offset(x, edge)
                right += width
            }
        }
        val down = dy - top
        val d2 = right * right + down * down
        val u = 0.5f * (1f + (a * a - b * b) / d2)
        val v = sqrt(max(0f, a * a / d2 - u * u))
        return Offset(right * u + down * v, top + down * u - right * v)
    }

    private fun point(
        tangent: Offset,
        heightA: Float,
        heightB: Float,
        ra: Float,
        rb: Float,
        flatA: Boolean,
        flatB: Boolean,
    ): Offset {
        val dh = heightB - heightA
        // 一侧的直边已越过另一侧的圆心时，交点在直线或邻接弧段上。
        if (flatA && flatB && distance <= 0f && heightA + ra == heightB + rb) {
            return origin + normal * (distance * 0.5f) + tangent * (heightA + ra)
        }
        if (flatA && ra - dh <= rb) {
            val y = max(0f, ra - dh)
            val x = distance - sqrt(max(0f, rb * rb - y * y))
            if (x <= 0f) return origin + normal * x + tangent * (heightA + ra)
        }
        if (flatB && rb + dh <= ra) {
            val y = max(0f, rb + dh)
            val x = sqrt(max(0f, ra * ra - y * y))
            if (x >= distance) return origin + normal * x + tangent * (heightB + rb)
        }
        val atB = distance - rb
        val atA = distance - ra
        val x: Float
        val y: Float
        if (dh > 0f && ra * ra - atB * atB <= dh * dh) {
            x = max(atB, -ra)
            y = heightA + sqrt(max(0f, ra * ra - x * x))
        } else if (dh < 0f && rb * rb - atA * atA <= dh * dh) {
            x = min(ra, distance + rb)
            y = heightB + sqrt(max(0f, rb * rb - atA * atA))
        } else {
            val d2 = distance * distance + dh * dh
            if (d2 <= 0.000001f) return origin + tangent * (heightA + min(ra, rb))
            val nested = (ra - rb) * (ra - rb) >= d2
            val u = if (nested) {
                if (ra > rb) 1f + rb / sqrt(d2) else -ra / sqrt(d2)
            } else 0.5f * (1f + (ra * ra - rb * rb) / d2)
            val v = if (nested) 0f else sqrt(max(0f, ra * ra / d2 - u * u))
            x = u * distance - v * dh
            y = heightA + u * dh + v * distance
        }
        return origin + normal * x + tangent * y
    }
}

internal fun GlassMeltNeighbor.solidOutline(): Outline {
    val r = cornerRadius
    return Continuity.Default.createRoundedRectangleOutline(
        Size(halfWidth * 2f, halfHeight * 2f), r, r, r, r,
    )
}
