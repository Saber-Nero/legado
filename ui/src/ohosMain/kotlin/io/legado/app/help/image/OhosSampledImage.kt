@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.legado.app.help.image

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import cnames.structs.OH_DecodingOptions
import cnames.structs.OH_ImageSourceNative
import cnames.structs.OH_PixelmapNative
import cnames.structs.OH_Pixelmap_ImageInfo
import io.legado.app.ui.book.read.page.provider.ImageSize
import kotlinx.cinterop.*
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.impl.use
import platform.ImageKit.Image_NativeModule.*

/** 只在缩小足以抵消 PixelMap → RGBA → CPF 的中间拷贝时才使用原生采样。 */
internal fun sampledImageSize(width: Int, height: Int, maxDim: Int): ImageSize? {
    val longest = maxOf(width, height)
    if (width <= 0 || height <= 0 || maxDim <= 0 || maxDim > longest / 2) return null
    fun scale(edge: Int) = (edge.toLong() * maxDim / longest).toInt().coerceAtLeast(1)
    val w = scale(width)
    val h = scale(height)
    // Kotlin 字节数组与行宽都使用 Int。限制额外 RGBA 暂存为 32 MiB。
    if (w.toLong() * h > 8L * 1024 * 1024) return null
    return ImageSize(w, h)
}

/**
 * 仅用于有尺寸约束的静态图。ImageKit 直接请求目标尺寸，保留 CPF 作为兼容回退。
 * 整个原生调用期间固定输入，按创建逆序释放句柄；返回的 Compose 位图不借用 PixelMap。
 */
internal fun decodeOhosThumbnail(bytes: ByteArray, maxDim: Int): ImageBitmap? {
    if (maxDim <= 0 || bytes.size < 16) return null
    // JPEG、PNG、WebP。GIF 和 SVG 等保持原有渲染路径。
    val first = bytes[0].toInt() and 0xff
    if (first != 0xff && first != 0x89 && first != 'R'.code) return null
    val original = probeImageSize(bytes) ?: return null
    val target = sampledImageSize(original.width, original.height, maxDim) ?: return null
    return bytes.usePinned { encoded ->
        memScoped {
            val src = alloc<CPointerVar<OH_ImageSourceNative>>()
            if (OH_ImageSourceNative_CreateFromData(
                    encoded.addressOf(0).reinterpret(), bytes.size.toULong(), src.ptr
                ) != IMAGE_SUCCESS) return null
            defer { OH_ImageSourceNative_Release(src.value) }

            val options = alloc<CPointerVar<OH_DecodingOptions>>()
            if (OH_DecodingOptions_Create(options.ptr) != IMAGE_SUCCESS) return null
            defer { OH_DecodingOptions_Release(options.value) }
            val size = alloc<Image_Size>()
            size.width = target.width.toUInt()
            size.height = target.height.toUInt()
            if (OH_DecodingOptions_SetDesiredSize(options.value, size.ptr) != IMAGE_SUCCESS ||
                OH_DecodingOptions_SetPixelFormat(options.value, PIXEL_FORMAT_RGBA_8888.toInt()) != IMAGE_SUCCESS
            ) return null

            val map = alloc<CPointerVar<OH_PixelmapNative>>()
            if (OH_ImageSourceNative_CreatePixelmap(src.value, options.value, map.ptr) != IMAGE_SUCCESS) return null
            defer { OH_PixelmapNative_Release(map.value) }
            val info = alloc<CPointerVar<OH_Pixelmap_ImageInfo>>()
            if (OH_PixelmapImageInfo_Create(info.ptr) != IMAGE_SUCCESS) return null
            defer { OH_PixelmapImageInfo_Release(info.value) }
            val width = alloc<UIntVar>()
            val height = alloc<UIntVar>()
            val format = alloc<IntVar>()
            val alpha = alloc<IntVar>()
            if (OH_PixelmapNative_GetImageInfo(map.value, info.value) != IMAGE_SUCCESS ||
                OH_PixelmapImageInfo_GetWidth(info.value, width.ptr) != IMAGE_SUCCESS ||
                OH_PixelmapImageInfo_GetHeight(info.value, height.ptr) != IMAGE_SUCCESS ||
                OH_PixelmapImageInfo_GetPixelFormat(info.value, format.ptr) != IMAGE_SUCCESS ||
                OH_PixelmapImageInfo_GetAlphaType(info.value, alpha.ptr) != IMAGE_SUCCESS ||
                width.value != size.width || height.value != size.height ||
                format.value.toUInt() != PIXEL_FORMAT_RGBA_8888
            ) return null
            val alphaType = when (alpha.value.toUInt()) {
                PIXELMAP_ALPHA_TYPE_OPAQUE -> ColorAlphaType.OPAQUE
                PIXELMAP_ALPHA_TYPE_PREMULTIPLIED -> ColorAlphaType.PREMUL
                PIXELMAP_ALPHA_TYPE_UNPREMULTIPLIED -> ColorAlphaType.UNPREMUL
                else -> return null
            }
            val pixels = ByteArray(target.width * target.height * 4)
            val length = alloc<ULongVar>()
            length.value = pixels.size.toULong()
            pixels.usePinned {
                if (OH_PixelmapNative_ReadPixels(map.value, it.addressOf(0).reinterpret(), length.ptr) != IMAGE_SUCCESS ||
                    length.value != pixels.size.toULong()
                ) return null
            }
            val raster = ImageInfo(target.width, target.height, ColorType.RGBA_8888, alphaType)
            Image.makeRaster(raster, pixels, target.width * 4).use { it.toComposeImageBitmap() }
        }
    }
}
