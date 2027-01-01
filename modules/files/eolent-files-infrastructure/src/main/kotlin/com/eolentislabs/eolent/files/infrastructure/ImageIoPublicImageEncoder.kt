package com.eolentislabs.eolent.files.infrastructure

import com.eolentislabs.eolent.files.application.PublicImageCopy
import com.eolentislabs.eolent.files.application.PublicImageEncoder
import com.eolentislabs.eolent.files.application.PublicImageRefusal
import com.eolentislabs.eolent.files.application.PublicImages
import org.w3c.dom.Node
import java.awt.RenderingHints
import java.awt.color.ColorSpace
import java.awt.color.ICC_ColorSpace
import java.awt.color.ICC_Profile
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.awt.image.ColorConvertOp
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.Semaphore
import java.util.zip.InflaterInputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.ImageWriteParam
import javax.imageio.event.IIOReadWarningListener
import javax.imageio.metadata.IIOMetadataNode
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The published copy of a picture with the JDK's own image reader and writer (module `java.desktop`; no library): the
 * picture is decoded into pixels, turned as its orientation says, converted to sRGB, scaled down and encoded anew, so
 * that nothing of the original but its pixels is in the copy. A JPEG in CMYK, which the JDK does not read, is refused.
 */
@Suppress("TooManyFunctions")
public class ImageIoPublicImageEncoder : PublicImageEncoder {
    // Up to four buffers of four bytes a pixel are held together (decoded, its copy under a colour profile, sRGB, turned):
    // about 800 MB at the largest size, so one picture at a time. Publishing is a person's act and rare.
    private val slots = Semaphore(1)

    override fun encode(
        content: InputStream,
        maxSide: Int,
    ): PublicImageCopy {
        require(maxSide >= 1) { "The longest side is at least one pixel." }
        slots.acquire()
        return try {
            encode(content.readBytes(), maxSide)
        } finally {
            slots.release()
        }
    }

    @Suppress("TooGenericExceptionCaught") // The readers of the JDK answer a damaged file with any runtime exception.
    private fun encode(
        bytes: ByteArray,
        maxSide: Int,
    ): PublicImageCopy {
        val jpeg = startsWith(bytes, JPEG)
        if (!jpeg && !startsWith(bytes, PNG)) return NOT_AN_IMAGE
        val reader = ImageIO.getImageReadersByFormatName(if (jpeg) "jpeg" else "png").next()
        return try {
            val decoded = decode(reader, bytes)
            when {
                decoded == null -> {
                    TOO_LARGE
                }

                else -> {
                    val upright = turn(toSrgb(decoded.first, decoded.second), orientation(bytes, jpeg))
                    write(scale(upright, maxSide), jpeg)
                }
            }
        } catch (_: Exception) {
            NOT_AN_IMAGE
        } finally {
            reader.dispose()
        }
    }

    // Null when the header says the picture is too large. The second value is the profile the reader did not apply.
    private fun decode(
        reader: ImageReader,
        bytes: ByteArray,
    ): Pair<BufferedImage, ICC_Profile?>? {
        var cut = false
        reader.addIIOReadWarningListener(
            IIOReadWarningListener { _, warning ->
                // A file cut short is read all the same, with a warning: the missing part would be whatever is there.
                if (warning.contains("premature end", ignoreCase = true) || warning.contains("truncated", ignoreCase = true)) cut = true
            },
        )
        MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            reader.setInput(input, true, false)
            // From the header, before a pixel is decoded.
            if (reader.getWidth(0).toLong() * reader.getHeight(0) > PublicImages.MAX_PIXELS) return null
            val profile = if (reader.formatName.equals("png", ignoreCase = true)) pngProfile(reader) else null
            val image = reader.read(0)
            check(!cut) { "The picture is cut short." }
            return image to profile
        }
    }

    // The JPEG reader applies an embedded ICC profile by itself; the PNG reader only reports it.
    private fun pngProfile(reader: ImageReader): ICC_Profile? {
        val metadata = reader.getImageMetadata(0) ?: return null
        val tree = metadata.getAsTree(metadata.nativeMetadataFormatName) as Node
        val children = tree.childNodes
        val chunk =
            (0 until children.length).map { children.item(it) }.firstOrNull { it.nodeName == "iCCP" } as? IIOMetadataNode
                ?: return null
        val compressed = chunk.userObject as? ByteArray ?: return null
        val profile =
            InflaterInputStream(ByteArrayInputStream(compressed)).use { it.readNBytes(MAX_PROFILE + 1) }
        return if (profile.size > MAX_PROFILE) null else runCatching { ICC_Profile.getInstance(profile) }.getOrNull()
    }

    // A new buffer in sRGB; with alpha where the picture has it.
    private fun toSrgb(
        source: BufferedImage,
        profile: ICC_Profile?,
    ): BufferedImage {
        val type = if (source.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val target = BufferedImage(source.width, source.height, type)
        // A profile of another kind of picture than the pixels (a gray profile on colours) is left alone.
        val space = profile?.let { ICC_ColorSpace(it) }
        if (space != null && space.type == ColorSpace.TYPE_RGB && source.colorModel.colorSpace.type == ColorSpace.TYPE_RGB) {
            val raw = BufferedImage(source.width, source.height, type)
            raw.createGraphics().run {
                drawImage(source, 0, 0, null)
                dispose()
            }
            // The numbers of the pixels are numbers of the profile's space: converted row by row into sRGB.
            val convert = ColorConvertOp(space, ColorSpace.getInstance(ColorSpace.CS_sRGB), null)
            val colours = raw.raster.createWritableChild(0, 0, raw.width, raw.height, 0, 0, intArrayOf(0, 1, 2))
            convert.filter(colours, target.raster.createWritableChild(0, 0, raw.width, raw.height, 0, 0, intArrayOf(0, 1, 2)))
            if (source.colorModel.hasAlpha()) {
                target.alphaRaster.setRect(raw.alphaRaster)
            }
            return target
        }
        target.createGraphics().run {
            drawImage(source, 0, 0, null)
            dispose()
        }
        return target
    }

    // The eight orientations of EXIF, as the transform that puts the stored pixels upright.
    private fun turn(
        source: BufferedImage,
        orientation: Int,
    ): BufferedImage {
        if (orientation !in TURNED) return source
        val w = source.width.toDouble()
        val h = source.height.toDouble()
        val transform =
            when (orientation) {
                2 -> AffineTransform(-1.0, 0.0, 0.0, 1.0, w, 0.0)
                3 -> AffineTransform(-1.0, 0.0, 0.0, -1.0, w, h)
                4 -> AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, h)
                5 -> AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
                6 -> AffineTransform(0.0, 1.0, -1.0, 0.0, h, 0.0)
                7 -> AffineTransform(0.0, -1.0, -1.0, 0.0, h, w)
                else -> AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w)
            }
        val sideways = orientation >= 5
        val target =
            BufferedImage(if (sideways) source.height else source.width, if (sideways) source.width else source.height, source.type)
        target.createGraphics().run {
            drawImage(source, transform, null)
            dispose()
        }
        return target
    }

    // Never scaled up. Halved step by step first: one bilinear step over a large factor would skip pixels.
    private fun scale(
        source: BufferedImage,
        maxSide: Int,
    ): BufferedImage {
        val longer = max(source.width, source.height)
        if (longer <= maxSide) return source
        val width = max(1, (source.width.toDouble() * maxSide / longer).roundToInt())
        val height = max(1, (source.height.toDouble() * maxSide / longer).roundToInt())
        var current = source
        while (current.width / 2 >= width && current.height / 2 >= height) {
            current = draw(current, current.width / 2, current.height / 2)
        }
        return if (current.width == width && current.height == height) current else draw(current, width, height)
    }

    private fun draw(
        source: BufferedImage,
        width: Int,
        height: Int,
    ): BufferedImage {
        val target = BufferedImage(width, height, source.type)
        target.createGraphics().run {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            drawImage(source, 0, 0, width, height, null)
            dispose()
        }
        return target
    }

    // A new picture with no metadata of its own, so nothing of the original can be in it.
    private fun write(
        image: BufferedImage,
        jpeg: Boolean,
    ): PublicImageCopy {
        val bytes = ByteArrayOutputStream()
        val writer = ImageIO.getImageWritersByFormatName(if (jpeg) "jpeg" else "png").next()
        try {
            MemoryCacheImageOutputStream(bytes).use { output ->
                writer.output = output
                val parameters = writer.defaultWriteParam
                if (jpeg) {
                    parameters.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    parameters.compressionQuality = JPEG_QUALITY
                }
                writer.write(null, IIOImage(image, null, null), parameters)
            }
        } finally {
            writer.dispose()
        }
        return PublicImageCopy.Encoded(bytes.toByteArray(), if (jpeg) "image/jpeg" else "image/png")
    }

    // The orientation of EXIF: in the APP1 segment of a JPEG, in the eXIf chunk of a PNG; 1 when there is none.
    private fun orientation(
        bytes: ByteArray,
        jpeg: Boolean,
    ): Int = (if (jpeg) jpegExif(bytes) else pngExif(bytes))?.let { tiffOrientation(bytes, it.first, it.last + 1) } ?: 1

    private fun jpegExif(bytes: ByteArray): IntRange? {
        var at = 2
        while (at + SEGMENT <= bytes.size && bytes[at] == MARKER) {
            val marker = bytes[at + 1].toInt() and BYTE
            val length = number(bytes, at + 2, 2, false)
            // The pixels begin: no metadata follows that a camera writes.
            if (marker == START_OF_SCAN || length < 2 || at + 2 + length > bytes.size) return null
            if (marker == APP1 && length >= 2 + EXIF.size && EXIF.indices.all { bytes[at + SEGMENT + it] == EXIF[it] }) {
                return at + SEGMENT + EXIF.size until at + 2 + length.toInt()
            }
            at += 2 + length.toInt()
        }
        return null
    }

    private fun pngExif(bytes: ByteArray): IntRange? {
        var at = PNG.size
        while (at + CHUNK <= bytes.size) {
            val length = number(bytes, at, WORD, false)
            val type = String(bytes, at + WORD, WORD, Charsets.US_ASCII)
            if (length < 0 || at + CHUNK + length > bytes.size) return null
            if (type == "eXIf") return at + 2 * WORD until at + 2 * WORD + length.toInt()
            at += CHUNK + length.toInt()
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun tiffOrientation(
        bytes: ByteArray,
        start: Int,
        end: Int,
    ): Int? {
        if (end - start < TIFF_HEADER) return null
        val little = bytes[start] == 'I'.code.toByte()
        val directory = number(bytes, start + WORD, WORD, little)
        if (directory < TIFF_HEADER || start + directory + 2 > end) return null
        val first = start + directory.toInt()
        val entries = number(bytes, first, 2, little).toInt()
        for (i in 0 until entries) {
            val entry = first + 2 + i * ENTRY
            if (entry + ENTRY > end) return null
            if (number(bytes, entry, 2, little) == ORIENTATION_TAG) return number(bytes, entry + 2 * WORD, 2, little).toInt()
        }
        return null
    }

    private fun number(
        bytes: ByteArray,
        at: Int,
        length: Int,
        little: Boolean,
    ): Long =
        (0 until length).fold(0L) { value, i ->
            (value shl Byte.SIZE_BITS) or
                (bytes[at + if (little) length - 1 - i else i].toLong() and BYTE.toLong())
        }

    private fun startsWith(
        bytes: ByteArray,
        magic: ByteArray,
    ): Boolean = bytes.size >= magic.size && magic.indices.all { bytes[it] == magic[it] }

    private companion object {
        val NOT_AN_IMAGE = PublicImageCopy.Refused(PublicImageRefusal.NOT_AN_IMAGE)
        val TOO_LARGE = PublicImageCopy.Refused(PublicImageRefusal.TOO_LARGE)
        val JPEG = byteArrayOf(-1, -40, -1)
        val PNG = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        val EXIF = byteArrayOf(69, 120, 105, 102, 0, 0)
        const val MARKER = (-1).toByte()
        const val BYTE = 0xFF
        const val APP1 = 0xE1
        const val START_OF_SCAN = 0xDA
        const val SEGMENT = 4
        const val CHUNK = 12
        const val WORD = 4
        const val TIFF_HEADER = 8
        const val ENTRY = 12
        const val ORIENTATION_TAG = 0x0112L
        const val JPEG_QUALITY = 0.85f
        const val MAX_PROFILE = 4_194_304

        // The orientations of EXIF that are not upright already.
        val TURNED = 2..8
    }
}
