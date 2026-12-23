package com.example.engine.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.opengl.GLES20
import android.opengl.GLUtils
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.example.domain.model.CanvasFitMode
import com.example.domain.model.ChromaKeySettings
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure math utilities shared by ChromaKey shaders (GLSL & AGSL) and unit tests.
 */
object ChromaKeyMath {

    data class KeyEvaluation(
        val alpha: Float,
        val r: Float,
        val g: Float,
        val b: Float
    )

    fun evaluatePixel(
        r: Float,
        g: Float,
        b: Float,
        keyColorArgb: Long,
        intensity: Float,
        shadow: Float
    ): KeyEvaluation {
        val safeIntensity = intensity.coerceIn(0f, 1f)
        if (safeIntensity <= 0.005f) {
            return KeyEvaluation(1f, r, g, b)
        }
        val safeShadow = shadow.coerceIn(0f, 1f)
        val argb = keyColorArgb.toInt()
        val kr = ((argb shr 16) and 0xFF) / 255f
        val kg = ((argb shr 8) and 0xFF) / 255f
        val kb = (argb and 0xFF) / 255f

        val pixY = 0.299f * r + 0.587f * g + 0.114f * b
        val pixCb = -0.168736f * r - 0.331264f * g + 0.5f * b
        val pixCr = 0.5f * r - 0.418688f * g - 0.081312f * b

        val keyY = 0.299f * kr + 0.587f * kg + 0.114f * kb
        val keyCb = -0.168736f * kr - 0.331264f * kg + 0.5f * kb
        val keyCr = 0.5f * kr - 0.418688f * kg - 0.081312f * kb

        val keyChroma = sqrt(keyCb * keyCb + keyCr * keyCr)
        val chromaStrength = (keyChroma / 0.12f).coerceIn(0f, 1f)

        // Blend raw chroma delta with brightness-normalized chroma delta as Shadow increases
        val rawCbDiff = pixCb - keyCb
        val rawCrDiff = pixCr - keyCr
        val rawChromaDist = sqrt(rawCbDiff * rawCbDiff + rawCrDiff * rawCrDiff)

        val pixNormDenom = (pixY + 0.14f).coerceAtLeast(0.14f)
        val keyNormDenom = (keyY + 0.14f).coerceAtLeast(0.14f)
        val normCbDiff = (pixCb / pixNormDenom) - (keyCb / keyNormDenom)
        val normCrDiff = (pixCr / pixNormDenom) - (keyCr / keyNormDenom)
        val normChromaDist = sqrt(normCbDiff * normCbDiff + normCrDiff * normCrDiff) * 0.55f

        val chromaDist = rawChromaDist + (normChromaDist - rawChromaDist) * (0.25f + 0.65f * safeShadow)

        val lumaDiff = abs(pixY - keyY)
        val lumaWeightChroma = 0.28f + (0.04f - 0.28f) * safeShadow
        val lumaWeight = 0.85f + (lumaWeightChroma - 0.85f) * chromaStrength

        val dist = sqrt(chromaDist * chromaDist + (lumaDiff * lumaWeight) * (lumaDiff * lumaWeight))

        val threshold = 0.015f + safeIntensity * 0.48f
        val feather = 0.03f + safeShadow * 0.22f
        val t = ((dist - threshold) / feather).coerceIn(0f, 1f)
        val alpha = t * t * (3f - 2f * t)

        // Edge & hue spill suppression
        val spillZone = ((dist - threshold) / (feather * 1.8f + 0.08f)).coerceIn(0f, 1f)
        val spillSmooth = spillZone * spillZone * (3f - 2f * spillZone)
        val spillFactor = (1f - spillSmooth) * (safeIntensity * 1.35f).coerceIn(0f, 1f) * chromaStrength * 0.72f
        val outR = r + (pixY - r) * spillFactor
        val outG = g + (pixY - g) * spillFactor
        val outB = b + (pixY - b) * spillFactor

        return KeyEvaluation(
            alpha = alpha,
            r = outR.coerceIn(0f, 1f),
            g = outG.coerceIn(0f, 1f),
            b = outB.coerceIn(0f, 1f)
        )
    }

    /**
     * Maps normalized texture UV coordinates [0..1] into aspect-correct coordinates for a
     * replacement VFX background image in FILL (center-crop) or FIT (letterbox) mode.
     */
    fun mapBackgroundUv(
        u: Float,
        v: Float,
        inputAspect: Float,
        bgAspect: Float,
        fillMode: CanvasFitMode
    ): Pair<Float, Float> {
        val safeIn = inputAspect.coerceAtLeast(0.05f)
        val safeBg = bgAspect.coerceAtLeast(0.05f)
        val ratio = safeIn / safeBg
        return if (fillMode == CanvasFitMode.FIT) {
            if (ratio > 1f) {
                ((u - 0.5f) * ratio + 0.5f) to v
            } else {
                u to ((v - 0.5f) / ratio + 0.5f)
            }
        } else {
            if (ratio > 1f) {
                u to ((v - 0.5f) / ratio + 0.5f)
            } else {
                ((u - 0.5f) * ratio + 0.5f) to v
            }
        }
    }
}

/**
 * Real pixel-level YCbCr Chroma Key shader effect for Media3 playback (API < 33) and Transformer export.
 * Supports compositing keyed-out background pixels onto a chosen VFX replacement image
 * ([ChromaKeySettings.backgroundImagePath] / [ChromaKeySettings.backgroundImageUri]), solid [backgroundArgb],
 * or transparent alpha when [backgroundArgb] is null and no background image is configured.
 */
@OptIn(UnstableApi::class)
class ChromaKeyGlEffect(
    private val settings: ChromaKeySettings,
    private val backgroundArgb: Int? = null
) : GlEffect {

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean {
        return !settings.enabled || settings.tolerance <= 0.005f
    }

    @Throws(VideoFrameProcessingException::class)
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return ChromaKeyShaderProgram(context, settings, backgroundArgb, useHdr)
    }
}

@OptIn(UnstableApi::class)
private class ChromaKeyShaderProgram(
    context: Context,
    private val settings: ChromaKeySettings,
    backgroundArgb: Int?,
    useHdr: Boolean
) : BaseGlShaderProgram(useHdr, 1) {

    private val glProgram: GlProgram
    private var bgTextureId: Int = 0
    private var bgAspect: Float = 16f / 9f
    private var inputAspect: Float = 16f / 9f

    init {
        try {
            glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            val argb = settings.keyColorArgb.toInt()
            val kr = ((argb shr 16) and 0xFF) / 255f
            val kg = ((argb shr 8) and 0xFF) / 255f
            val kb = (argb and 0xFF) / 255f

            glProgram.setFloatsUniform("uKeyColor", floatArrayOf(kr, kg, kb))
            glProgram.setFloatUniform("uIntensity", settings.tolerance.coerceIn(0f, 1f))
            glProgram.setFloatUniform("uShadow", settings.softness.coerceIn(0f, 1f))

            if (backgroundArgb != null) {
                val br = ((backgroundArgb shr 16) and 0xFF) / 255f
                val bg = ((backgroundArgb shr 8) and 0xFF) / 255f
                val bb = (backgroundArgb and 0xFF) / 255f
                glProgram.setFloatsUniform("uBgColor", floatArrayOf(br, bg, bb))
                glProgram.setFloatUniform("uHasBg", 1f)
            } else {
                glProgram.setFloatsUniform("uBgColor", floatArrayOf(0f, 0f, 0f))
                glProgram.setFloatUniform("uHasBg", 0f)
            }

            val loadedBg = loadBackgroundBitmap(context, settings)
            if (loadedBg != null) {
                bgAspect = (loadedBg.width.toFloat() / loadedBg.height.coerceAtLeast(1).toFloat()).coerceAtLeast(0.05f)
                bgTextureId = uploadBitmapTexture(loadedBg)
                loadedBg.recycle()
            }
            glProgram.setFloatUniform("uHasBgImage", if (bgTextureId != 0) 1f else 0f)
            glProgram.setFloatUniform("uBgAspect", bgAspect)
            glProgram.setFloatUniform("uInputAspect", inputAspect)
            glProgram.setFloatUniform("uBgFillMode", if (settings.backgroundFitMode == CanvasFitMode.FIT) 0f else 1f)
        } catch (e: GlUtil.GlException) {
            releaseBgTextureSafe()
            throw VideoFrameProcessingException(e)
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        if (inputWidth > 0 && inputHeight > 0) {
            inputAspect = (inputWidth.toFloat() / inputHeight.toFloat()).coerceAtLeast(0.05f)
        }
        return Size(inputWidth, inputHeight)
    }

    @Throws(VideoFrameProcessingException::class)
    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setSamplerTexIdUniform("uBgSampler", if (bgTextureId != 0) bgTextureId else inputTexId, 1)
            glProgram.setFloatUniform("uInputAspect", inputAspect)
            glProgram.setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
            )
            glProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    @Throws(VideoFrameProcessingException::class)
    override fun release() {
        super.release()
        releaseBgTextureSafe()
        try {
            glProgram.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    private fun releaseBgTextureSafe() {
        if (bgTextureId != 0) {
            runCatching {
                GLES20.glDeleteTextures(1, intArrayOf(bgTextureId), 0)
            }
            bgTextureId = 0
        }
    }

    private fun loadBackgroundBitmap(context: Context, ck: ChromaKeySettings): Bitmap? {
        if (!ck.hasBackgroundImage) return null
        val pathCandidate = ck.backgroundImagePath?.takeIf { it.isNotBlank() }
        val uriCandidate = ck.backgroundImageUri?.takeIf { it.isNotBlank() }
        val maxDim = 1920
        return runCatching {
            if (pathCandidate != null) {
                val f = File(pathCandidate.removePrefix("file://"))
                if (f.exists() && f.length() > 0L) {
                    return@runCatching decodeDownsampledFile(f.absolutePath, maxDim)
                }
            }
            if (uriCandidate != null) {
                val parsed = Uri.parse(uriCandidate)
                if (parsed.scheme == "file" && !parsed.path.isNullOrBlank()) {
                    val f = File(parsed.path!!)
                    if (f.exists() && f.length() > 0L) {
                        return@runCatching decodeDownsampledFile(f.absolutePath, maxDim)
                    }
                } else if (parsed.scheme == "content") {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    context.contentResolver.openInputStream(parsed)?.use {
                        BitmapFactory.decodeStream(it, null, bounds)
                    }
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    return@runCatching context.contentResolver.openInputStream(parsed)?.use {
                        BitmapFactory.decodeStream(it, null, opts)
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun decodeDownsampledFile(path: String, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun computeInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        val largest = max(width, height)
        while (largest / sample > maxDim) {
            sample *= 2
        }
        return sample
    }

    private fun uploadBitmapTexture(bitmap: Bitmap): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        if (texId == 0) return 0
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        return texId
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = vec2(
                    aFramePosition.x * 0.5 + 0.5,
                    aFramePosition.y * 0.5 + 0.5
                );
            }
        """

        private const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform sampler2D uBgSampler;
            uniform vec3 uKeyColor;
            uniform float uIntensity;
            uniform float uShadow;
            uniform vec3 uBgColor;
            uniform float uHasBg;
            uniform float uHasBgImage;
            uniform float uBgAspect;
            uniform float uInputAspect;
            uniform float uBgFillMode;
            varying vec2 vTexSamplingCoord;

            vec2 mapBgUv(vec2 uv) {
                float ratio = max(uInputAspect, 0.05) / max(uBgAspect, 0.05);
                vec2 mapped = uv;
                if (uBgFillMode < 0.5) {
                    if (ratio > 1.0) {
                        mapped.x = (uv.x - 0.5) * ratio + 0.5;
                    } else {
                        mapped.y = (uv.y - 0.5) / ratio + 0.5;
                    }
                } else {
                    if (ratio > 1.0) {
                        mapped.y = (uv.y - 0.5) / ratio + 0.5;
                    } else {
                        mapped.x = (uv.x - 0.5) * ratio + 0.5;
                    }
                }
                return vec2(mapped.x, 1.0 - mapped.y);
            }

            void main() {
                vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
                if (uIntensity <= 0.005) {
                    gl_FragColor = src;
                    return;
                }

                float pixY = 0.299 * src.r + 0.587 * src.g + 0.114 * src.b;
                vec2 pixCbCr = vec2(
                    -0.168736 * src.r - 0.331264 * src.g + 0.500000 * src.b,
                     0.500000 * src.r - 0.418688 * src.g - 0.081312 * src.b
                );

                float keyY = 0.299 * uKeyColor.r + 0.587 * uKeyColor.g + 0.114 * uKeyColor.b;
                vec2 keyCbCr = vec2(
                    -0.168736 * uKeyColor.r - 0.331264 * uKeyColor.g + 0.500000 * uKeyColor.b,
                     0.500000 * uKeyColor.r - 0.418688 * uKeyColor.g - 0.081312 * uKeyColor.b
                );

                float keyChroma = length(keyCbCr);
                float chromaStrength = clamp(keyChroma / 0.12, 0.0, 1.0);

                float rawChromaDist = length(pixCbCr - keyCbCr);
                vec2 pixNormCbCr = pixCbCr / max(pixY + 0.14, 0.14);
                vec2 keyNormCbCr = keyCbCr / max(keyY + 0.14, 0.14);
                float normChromaDist = length(pixNormCbCr - keyNormCbCr) * 0.55;

                float chromaDist = mix(rawChromaDist, normChromaDist, 0.25 + 0.65 * uShadow);
                float lumaDiff = abs(pixY - keyY);
                float lumaWeight = mix(0.85, mix(0.28, 0.04, uShadow), chromaStrength);

                float dist = sqrt(chromaDist * chromaDist + (lumaDiff * lumaWeight) * (lumaDiff * lumaWeight));

                float threshold = 0.015 + uIntensity * 0.48;
                float feather = 0.03 + uShadow * 0.22;
                float alpha = smoothstep(threshold, threshold + feather, dist);

                float spillZone = smoothstep(threshold, threshold + feather * 1.8 + 0.08, dist);
                float spillFactor = (1.0 - spillZone) * clamp(uIntensity * 1.35, 0.0, 1.0) * chromaStrength * 0.72;
                vec3 despilled = mix(src.rgb, vec3(pixY), spillFactor);

                float finalAlpha = src.a * alpha;
                if (uHasBgImage > 0.5) {
                    vec2 bgUv = mapBgUv(vTexSamplingCoord);
                    vec3 bgPixel = uBgColor;
                    if (bgUv.x >= 0.0 && bgUv.x <= 1.0 && bgUv.y >= 0.0 && bgUv.y <= 1.0) {
                        bgPixel = texture2D(uBgSampler, bgUv).rgb;
                    }
                    vec3 composited = mix(bgPixel, despilled, finalAlpha);
                    gl_FragColor = vec4(composited, 1.0);
                } else if (uHasBg > 0.5) {
                    vec3 composited = mix(uBgColor, despilled, finalAlpha);
                    gl_FragColor = vec4(composited, 1.0);
                } else {
                    gl_FragColor = vec4(despilled * finalAlpha, finalAlpha);
                }
            }
        """
    }
}
