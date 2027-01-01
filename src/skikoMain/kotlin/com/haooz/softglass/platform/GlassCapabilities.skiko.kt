package com.haooz.softglass.platform

import androidx.compose.ui.graphics.Canvas

actual fun isRenderEffectSupported(): Boolean = true
actual fun isRuntimeShaderSupported(): Boolean = true
actual fun isRuntimeShaderEffectSupported(): Boolean = true
actual fun isSoftGlassShaderAvailable(): Boolean = true

internal actual fun Canvas.retainsChildLayers(): Boolean = false
