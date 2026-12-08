package com.haooz.softglass.internal

/**
 * 正在构建的效果链外扩量
 * 只在效果链求值期间（同步、同一线程）有值；求值结束即恢复原值。
 */
internal object LiveShaderBuildScope {
    var panelPadding: Float = 0f
        private set

    inline fun <R> with(padding: Float, block: () -> R): R {
        val previous = panelPadding
        panelPadding = padding
        try {
            return block()
        } finally {
            panelPadding = previous
        }
    }
}
