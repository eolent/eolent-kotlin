package com.eolentislabs.eolent.files.infrastructure

import com.eolentislabs.eolent.files.application.PublicImageCopy
import com.eolentislabs.eolent.files.application.PublicImageRefusal
import java.awt.Color
import java.awt.color.ColorSpace
import java.awt.color.ICC_Profile
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImageIoPublicImageEncoderTest {
    private val encoder = ImageIoPublicImageEncoder()

    private fun encode(
        bytes: ByteArray,
        maxSide: Int = 1600,
    ) = encoder.encode(ByteArrayInputStream(bytes), maxSide)

    private fun copy(
        bytes: ByteArray,
        maxSide: Int = 1600,
    ) = encode(bytes, maxSide) as PublicImageCopy.Encoded

    private fun pixels(copy: PublicImageCopy.Encoded): BufferedImage = ImageIO.read(ByteArrayInputStream(copy.content))

    private fun refusal(bytes: ByteArray) = (encode(bytes) as PublicImageCopy.Refused).reason

    private fun picture(
        format: String,
        width: Int = 40,
        height: Int = 20,
        type: Int = BufferedImage.TYPE_INT_RGB,
        left: Color = Color.RED,
        right: Color = Color.BLUE,
    ): ByteArray {
        val image = BufferedImage(width, height, type)
        image.createGraphics().run {
            color = right
            fillRect(0, 0, width, height)
            color = left
            fillRect(0, 0, width / 2, height)
            dispose()
        }
        return ByteArrayOutputStream().also { assertTrue(ImageIO.write(image, format, it)) }.toByteArray()
    }

    // An APP1 segment with EXIF: the orientation, then a text where a camera keeps the place.
    private fun withExif(
        jpeg: ByteArray,
        orientation: Int,
    ): ByteArray {
        val tiff =
            byteArrayOf(77, 77, 0, 42, 0, 0, 0, 8, 0, 1, 1, 18, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0) +
                SECRET.toByteArray()
        val body = "Exif".toByteArray() + byteArrayOf(0, 0) + tiff
        val length = body.size + 2
        return jpeg.copyOfRange(0, 2) + byteArrayOf(-1, -31, (length shr 8).toByte(), length.toByte()) + body +
            jpeg.copyOfRange(2, jpeg.size)
    }

    private fun number(value: Int) = byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())

    private fun chunk(
        type: String,
        data: ByteArray,
    ): ByteArray {
        val body = type.toByteArray() + data
        return number(data.size) + body + number(CRC32().apply { update(body) }.value.toInt())
    }

    // After the header chunk: 8 bytes of signature and 25 of IHDR.
    private fun withChunk(
        png: ByteArray,
        chunk: ByteArray,
    ) = png.copyOfRange(0, 33) + chunk + png.copyOfRange(33, png.size)

    private fun assertRed(colour: Int) {
        val c = Color(colour)
        assertTrue(c.red > 200 && c.blue < 60, c.toString())
    }

    @Test
    fun `the orientation is applied and no metadata stays`() {
        // Where the red half is after the turn.
        val expected =
            mapOf(
                1 to (2 to 10),
                2 to (37 to 10),
                3 to (37 to 10),
                4 to (2 to 10),
                5 to (10 to 2),
                6 to (10 to 2),
                7 to (10 to 37),
                8 to (10 to 37),
            )
        for ((orientation, at) in expected) {
            val copy = copy(withExif(picture("jpeg"), orientation))
            assertEquals("image/jpeg", copy.contentType)
            val text = String(copy.content, Charsets.ISO_8859_1)
            assertFalse(SECRET in text || "Exif" in text)
            val image = pixels(copy)
            assertEquals(if (orientation < 5) 40 to 20 else 20 to 40, image.width to image.height, "orientation $orientation")
            assertRed(image.getRGB(at.first, at.second))
        }
    }

    @Test
    fun `a picture is scaled down and never up`() {
        val large = pixels(copy(picture("png", 400, 200), 100))
        val small = pixels(copy(picture("png"), 100))
        assertEquals(listOf(100, 50, 40, 20), listOf(large.width, large.height, small.width, small.height))
        assertRed(large.getRGB(10, 25))
    }

    @Test
    fun `a text chunk stays behind and transparency stays`() {
        // Painting a clear colour over a clear picture leaves it clear: the right half is never painted.
        val png = picture("png", type = BufferedImage.TYPE_INT_ARGB, right = Color(0, 0, 0, 0))
        val copy = copy(withChunk(png, chunk("tEXt", "Comment\u0000$SECRET".toByteArray())))
        assertEquals("image/png", copy.contentType)
        assertFalse(SECRET in String(copy.content, Charsets.ISO_8859_1))
        assertEquals(0, pixels(copy).getRGB(30, 3) ushr 24)
    }

    @Test
    fun `the colour profile of a png is converted to sRGB and left out`() {
        val grey = Color(128, 128, 128)
        val linear = ICC_Profile.getInstance(ColorSpace.CS_LINEAR_RGB).data
        val compressed = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(linear) } }.toByteArray()
        val png = withChunk(picture("png", left = grey, right = grey), chunk("iCCP", "p\u0000\u0000".toByteArray() + compressed))
        val copy = copy(png)
        assertFalse("iCCP" in String(copy.content, Charsets.ISO_8859_1))
        // 128 of a linear space is about 188 in sRGB.
        val red = Color(pixels(copy).getRGB(3, 3)).red
        assertTrue(red in 180..196, "$red")
    }

    @Test
    fun `what is not a whole jpeg or png is refused`() {
        val jpeg = picture("jpeg", 200, 200)
        val png = picture("png", 200, 200)
        val refused =
            listOf(
                "<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>".toByteArray(),
                "GIF89a".toByteArray(),
                "hello".toByteArray(),
                ByteArray(0),
                jpeg.copyOfRange(0, jpeg.size / 2),
                png.copyOfRange(0, png.size / 2),
                png.copyOfRange(0, 8) + "no picture".toByteArray(),
            )
        refused.forEachIndexed { index, bytes -> assertEquals(PublicImageRefusal.NOT_AN_IMAGE, refusal(bytes), "case $index") }
    }

    @Test
    fun `a header of extreme size is refused before a pixel is read`() {
        val header = chunk("IHDR", number(100_000) + number(100_000) + byteArrayOf(8, 2, 0, 0, 0))
        val png = picture("png")
        assertEquals(PublicImageRefusal.TOO_LARGE, refusal(png.copyOfRange(0, 8) + header + png.copyOfRange(33, png.size)))
    }

    private companion object {
        const val SECRET = "secret-place-50.0755N"
    }
}
