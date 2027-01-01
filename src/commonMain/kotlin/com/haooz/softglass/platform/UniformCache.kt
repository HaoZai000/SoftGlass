package com.haooz.softglass.platform

/**
 * uniform 写入缓存：同一 shader 实例上重复写相同值直接跳过。
 *
 * 实时路径每控件每帧重灌约 35 个 uniform，真正逐帧变化的只有尺寸 / 原点 / 展开进度少数几个；
 * 缓存省掉重复的 JNI（Android）/ builder（Skiko）写入且视觉不变。缓存记录该实例最后一次实际
 * 写入的值，共享同一 shader 的多个控件交替写入也不会漏写：值不同就走真实写入并更新缓存。
 */
internal class UniformCache {

    // 首次写入即使全为 0，也要初始化平台的实际 uniform。后续不同尺寸的 G2 面板复用缓冲。
    private val floats = HashMap<String, FloatArray>(160)
    private val ints = HashMap<String, IntArray>(16)
    private val colors = HashMap<String, Int>(8)
    fun setFloat1(name: String, value: Float): Boolean {
        val a = floats[name]
        if (a == null || a.size != 1) {
            floats[name] = floatArrayOf(value)
            return true
        }
        if (a[0] == value) return false
        a[0] = value
        return true
    }
    fun setFloat2(name: String, value1: Float, value2: Float): Boolean {
        val a = floats[name]
        if (a == null || a.size != 2) {
            floats[name] = floatArrayOf(value1, value2)
            return true
        }
        if (a[0] == value1 && a[1] == value2) return false
        a[0] = value1
        a[1] = value2
        return true
    }
    fun setFloat3(name: String, value1: Float, value2: Float, value3: Float): Boolean {
        val a = floats[name]
        if (a == null || a.size != 3) {
            floats[name] = floatArrayOf(value1, value2, value3)
            return true
        }
        if (a[0] == value1 && a[1] == value2 && a[2] == value3) return false
        a[0] = value1
        a[1] = value2
        a[2] = value3
        return true
    }
    fun setFloat4(name: String, value1: Float, value2: Float, value3: Float, value4: Float): Boolean {
        val a = floats[name]
        if (a == null || a.size != 4) {
            floats[name] = floatArrayOf(value1, value2, value3, value4)
            return true
        }
        if (a[0] == value1 && a[1] == value2 && a[2] == value3 && a[3] == value4) return false
        a[0] = value1
        a[1] = value2
        a[2] = value3
        a[3] = value4
        return true
    }
    fun setFloatArray(name: String, values: FloatArray): Boolean {
        val prev = floats[name]
        if (prev == null || prev.size != values.size) {
            floats[name] = values.copyOf()
        } else {
            if (prev.contentEquals(values)) return false
            values.copyInto(prev)
        }
        return true
    }
    fun setInt1(name: String, value: Int): Boolean {
        val a = ints[name]
        if (a == null || a.size != 1) {
            ints[name] = intArrayOf(value)
            return true
        }
        if (a[0] == value) return false
        a[0] = value
        return true
    }
    fun setInt2(name: String, value1: Int, value2: Int): Boolean {
        val a = ints[name]
        if (a == null || a.size != 2) {
            ints[name] = intArrayOf(value1, value2)
            return true
        }
        if (a[0] == value1 && a[1] == value2) return false
        a[0] = value1
        a[1] = value2
        return true
    }
    fun setInt3(name: String, value1: Int, value2: Int, value3: Int): Boolean {
        val a = ints[name]
        if (a == null || a.size != 3) {
            ints[name] = intArrayOf(value1, value2, value3)
            return true
        }
        if (a[0] == value1 && a[1] == value2 && a[2] == value3) return false
        a[0] = value1
        a[1] = value2
        a[2] = value3
        return true
    }
    fun setInt4(name: String, value1: Int, value2: Int, value3: Int, value4: Int): Boolean {
        val a = ints[name]
        if (a == null || a.size != 4) {
            ints[name] = intArrayOf(value1, value2, value3, value4)
            return true
        }
        if (a[0] == value1 && a[1] == value2 && a[2] == value3 && a[3] == value4) return false
        a[0] = value1
        a[1] = value2
        a[2] = value3
        a[3] = value4
        return true
    }
    fun setIntArray(name: String, values: IntArray): Boolean {
        val prev = ints[name]
        if (prev == null || prev.size != values.size) {
            ints[name] = values.copyOf()
        } else {
            if (prev.contentEquals(values)) return false
            values.copyInto(prev)
        }
        return true
    }
    fun setColor(name: String, argb: Int): Boolean {
        val prev = colors[name]
        if (prev == argb) return false
        colors[name] = argb
        return true
    }
}
