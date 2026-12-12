package com.mochyy.mochymusic.ui.player

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import com.mochyy.mochymusic.constants.PlayerBackgroundStyle
import kotlin.math.roundToInt

// how strongly white soft-lights an upcoming line, the brightest resting one; the dimmer states keep their share of it
internal const val SoftLightFill = 0.6f

// a copy this faint isn't drawn at all, so a settled line pays for one layer, not two
internal const val HiddenCopyAlpha = 0.002f

// soft light only exists as a layer blend from android 10, older phones keep the plain dimmed lines
internal val SoftLightSupported: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

// only the cover's own colours give soft light something to tint with, on black or grey it just turns the lines dim
internal val PlayerBackgroundStyle.takesSoftLight: Boolean
    get() = this == PlayerBackgroundStyle.COVER_GRADIENT ||
        this == PlayerBackgroundStyle.APPLE_MUSIC ||
        this == PlayerBackgroundStyle.AMBIENT

// the lyrics page blending straight onto the player's background; any layer between the lines and the background would blend them onto nothing, so each row draws the list's edge fade itself
@Stable
class LyricsBackdropBlend internal constructor(
    private val topFadeEnd: Float,
    private val bottomFadeStart: Float,
    // reads whatever moves the rows (scroll, the stagger, the page growing in), so a row's fade follows it
    private val track: () -> Unit,
) {
    internal var list: LayoutCoordinates? = null

    // native shader + matrix updated in-place per row to avoid Brush/ShaderBrush.createdSize allocations and sub-pixel canvas scaling
    private val maskShader = android.graphics.LinearGradient(
        0f,
        0f,
        0f,
        1f,
        intArrayOf(0, android.graphics.Color.BLACK, android.graphics.Color.BLACK, 0),
        floatArrayOf(0f, topFadeEnd, bottomFadeStart, 1f),
        android.graphics.Shader.TileMode.CLAMP,
    )
    private val maskMatrix = android.graphics.Matrix()
    private val maskPaint = android.graphics.Paint().apply {
        shader = maskShader
        xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
    }

    internal fun drawMask(scope: DrawScope, startY: Float, endY: Float) {
        val span = endY - startY
        if (span < 1f) return
        maskMatrix.setScale(1f, span)
        maskMatrix.postTranslate(0f, startY)
        maskShader.setLocalMatrix(maskMatrix)
        scope.drawIntoCanvas {
            it.nativeCanvas.drawRect(0f, 0f, scope.size.width, scope.size.height, maskPaint)
        }
    }

    // writes the fade's [startY, endY] in row pixels into outRange, returning true only while the row sits in a fade zone
    internal fun fadeRangeFor(scope: DrawScope, row: LayoutCoordinates?, outRange: FloatArray): Boolean {
        track()
        val list = list?.takeIf { it.isAttached } ?: return false
        val rowCoords = row?.takeIf { it.isAttached } ?: return false
        val listHeight = list.size.height.toFloat()
        val rowHeight = scope.size.height
        if (listHeight <= 1f || rowHeight <= 1f) return false
        val top = list.localPositionOf(rowCoords, Offset.Zero).y
        val bottom = list.localPositionOf(rowCoords, Offset(0f, rowHeight)).y
        if (!top.isFinite() || !bottom.isFinite()) return false
        if (top >= listHeight * topFadeEnd && bottom <= listHeight * bottomFadeStart) return false
        if (bottom - top < 1f) return false
        // list pixels to row pixels, so a row that's zoomed or still sliding in gets the fade where it really is
        val rowPerList = rowHeight / (bottom - top)
        val startY = -top * rowPerList
        val endY = (listHeight - top) * rowPerList
        if (!startY.isFinite() || !endY.isFinite() || endY - startY < 1f) return false
        outRange[0] = startY
        outRange[1] = endY
        return true
    }
}

// the list's edge fade on a row that draws normally; it only takes a buffer of its own while it's in the fade
@Composable
internal fun Modifier.lyricsEdgeFade(blend: LyricsBackdropBlend?): Modifier {
    if (blend == null) return this
    val layer = rememberGraphicsLayer()
    val coords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val fadeRange = remember { FloatArray(2) }
    return this
        .onPlaced { coords[0] = it }
        .drawWithContent {
            if (size.width < 1f || size.height < 1f) return@drawWithContent
            val hasMask = blend.fadeRangeFor(this, coords[0], fadeRange)
            if (!hasMask) {
                drawContent()
            } else {
                drawCopy(layer, alpha = 1f, blendMode = BlendMode.SrcOver, blur = null, maskBlend = blend, maskStartY = fadeRange[0], maskEndY = fadeRange[1])
            }
        }
}

// a lyric line as up to two copies: white soft-lit onto the background for the resting look, plain for the sung one; both only while it changes
@Composable
internal fun Modifier.softLightLine(
    blend: LyricsBackdropBlend,
    softAlpha: () -> Float,
    litAlpha: () -> Float,
    blur: () -> RenderEffect?,
    // the line's own zoom and drop, read so its fade moves with them
    moving: () -> Unit,
    // how much the soft copy lifts faint words back up to solid white before lighting the background with them, 1 for none
    softBoost: () -> Float = { 1f },
    // only allocate extra layers on rows that actually draw a lit or boosted copy (the active line), saving 2 RenderNodes per resting row
    needsLitLayer: Boolean = true,
    needsBoostLayer: Boolean = true,
): Modifier {
    val soft = rememberGraphicsLayer()
    val lit = if (needsLitLayer) rememberGraphicsLayer() else null
    val boosted = if (needsBoostLayer) rememberGraphicsLayer() else null
    val coords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val fadeRange = remember { FloatArray(2) }
    return this
        .onPlaced { coords[0] = it }
        .drawWithContent {
            if (size.width < 1f || size.height < 1f) return@drawWithContent
            moving()
            val hasMask = blend.fadeRangeFor(this, coords[0], fadeRange)
            val maskBlend = if (hasMask) blend else null
            val maskStartY = fadeRange[0]
            val maskEndY = fadeRange[1]
            val effect = blur()
            val softShare = softAlpha()
            val litShare = litAlpha()
            if (softShare > HiddenCopyAlpha) {
                drawCopy(soft, softShare, BlendMode.Softlight, effect, maskBlend, maskStartY, maskEndY, boostFilterFor(softBoost()), boosted)
            }
            if (litShare > HiddenCopyAlpha) {
                if (litShare >= 0.999f && effect == null && !hasMask) {
                    drawContent()
                } else if (lit != null) {
                    drawCopy(lit, litShare, BlendMode.SrcOver, effect, maskBlend, maskStartY, maskEndY)
                } else if (softShare <= HiddenCopyAlpha) {
                    // never reuse soft in the same frame after it was already drawn, or mutating its RenderNode clobbers the soft-lit copy
                    drawCopy(soft, litShare, BlendMode.SrcOver, effect, maskBlend, maskStartY, maskEndY)
                }
            }
        }
}

private fun ContentDrawScope.drawCopy(
    layer: GraphicsLayer,
    alpha: Float,
    blendMode: BlendMode,
    blur: RenderEffect?,
    maskBlend: LyricsBackdropBlend?,
    maskStartY: Float = 0f,
    maskEndY: Float = 1f,
    boost: ColorFilter? = null,
    boostLayer: GraphicsLayer? = null,
) {
    layer.alpha = alpha
    layer.blendMode = blendMode
    layer.renderEffect = blur
    // the fade wipes out whatever is under it, so the copy needs its own buffer even when nothing else asks for one
    layer.compositingStrategy = if (maskBlend != null) CompositingStrategy.Offscreen else CompositingStrategy.Auto
    layer.record {
        if (boost != null && boostLayer != null) {
            // lifted inside, since on the copy itself the lift ran after its fade, share and blur and undid them: lines stayed bright in the top fade, then snapped dim
            boostLayer.colorFilter = boost
            boostLayer.record { this@drawCopy.drawContent() }
            drawLayer(boostLayer)
        } else {
            this@drawCopy.drawContent()
        }
        maskBlend?.drawMask(this, maskStartY, maskEndY)
    }
    drawLayer(layer)
}

// boosts come in eighths, so a line easing its boost down reuses a handful of shared filters instead of making one a frame
private const val BoostStepsPerUnit = 8f
private val BoostFilters = arrayOfNulls<ColorFilter>(64)

// the white filter for one boost, or null for none
private fun boostFilterFor(boost: Float): ColorFilter? {
    val step = ((boost - 1f) * BoostStepsPerUnit).roundToInt().coerceAtMost(BoostFilters.lastIndex)
    if (step <= 0) return null
    BoostFilters[step]?.let { return it }
    val alphaScale = 1f + step / BoostStepsPerUnit
    // every pixel white, its alpha raised by the boost (clamped at opaque), so a faint glyph lights the background like a solid one
    return ColorFilter.colorMatrix(
        ColorMatrix(
            floatArrayOf(
                0f, 0f, 0f, 0f, 255f,
                0f, 0f, 0f, 0f, 255f,
                0f, 0f, 0f, 0f, 255f,
                0f, 0f, 0f, alphaScale, 0f,
            )
        )
    ).also { BoostFilters[step] = it }
}
