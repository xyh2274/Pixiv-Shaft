package ceui.pixiv.utils

import android.content.Context
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import ceui.lisa.activities.Shaft
import ceui.lisa.models.IllustsBean
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32

/**
 * 将 pixiv 作品信息写入图片元数据（双层写入策略）。
 *
 * 1. EXIF 标准字段 —— 通过 androidx.exifinterface 写入，仅 ASCII 内容
 *    —— 支持 JPEG / PNG(eXIf chunk) / WebP
 *
 * 2. XMP 数据包（UTF-8）—— dc:subject(keywords) / dc:title / dc:creator / dc:description
 *    —— JPEG：APP1 XMP 段；PNG：iTXt "XML:com.adobe.xmp" chunk
 *
 * 标签优先使用 pixiv 官方中文翻译（translated_name），无翻译时回退到原文 name。
 */
object ExifWriter {

    private val XMP_NAMESPACE = "http://ns.adobe.com/xap/1.0/\u0000"
    private val PNG_XMP_KEYWORD = "XML:com.adobe.xmp"

    private enum class ImageFormat { JPEG, PNG, WEBP, UNKNOWN }

    private fun detectImageFormat(filePath: String): ImageFormat {
        return try {
            val file = File(filePath)
            if (!file.exists() || file.length() < 12) return ImageFormat.UNKNOWN
            file.inputStream().use { input ->
                val head = ByteArray(12)
                val read = input.read(head)
                if (read < 4) return ImageFormat.UNKNOWN
                if (head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) ImageFormat.JPEG
                else if (head[0] == 0x89.toByte() && head[1] == 0x50.toByte() &&
                    head[2] == 0x4E.toByte() && head[3] == 0x47.toByte()) ImageFormat.PNG
                else if (read >= 12 && head[0] == 0x52.toByte() && head[1] == 0x49.toByte() &&
                    head[2] == 0x46.toByte() && head[3] == 0x46.toByte() &&
                    head[8] == 0x57.toByte() && head[9] == 0x45.toByte()) ImageFormat.WEBP
                else ImageFormat.UNKNOWN
            }
        } catch (e: Exception) {
            ImageFormat.UNKNOWN
        }
    }

    @JvmStatic
    fun isSupported(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        return ext in setOf("jpg", "jpeg", "png", "webp")
    }

    @JvmStatic
    fun isEnabled(): Boolean = Shaft.sSettings.isWriteExif()

    @JvmStatic
    fun writeToPath(filePath: String, illust: IllustsBean) {
        if (!isEnabled() || !isSupported(filePath)) return
        try {
            val exif = ExifInterface(filePath)
            applyExifAttributes(exif, illust)
            exif.saveAttributes()

            val keywords = collectKeywords(illust)
            injectXmpKeywords(filePath, illust, keywords)

            Timber.d("[EXIF] Written: %s, keywords=%d", filePath, keywords.size)
        } catch (e: Exception) {
            Timber.e(e, "[EXIF] Failed to write to %s", filePath)
        }
    }

    @JvmStatic
    fun writeToFile(file: File, illust: IllustsBean) {
        writeToPath(file.absolutePath, illust)
    }

    @JvmStatic
    fun writeToUri(context: Context, uri: Uri, fileName: String, illust: IllustsBean) {
        if (!isEnabled() || !isSupported(fileName)) return
        try {
            val scheme = uri.scheme
            if ("file".equals(scheme, ignoreCase = true)) {
                val path = uri.path
                if (path != null) writeToPath(path, illust)
            } else {
                writeToContentUri(context, uri, illust)
            }
        } catch (e: Exception) {
            Timber.e(e, "[EXIF] Failed to write to uri %s", uri)
        }
    }

    private fun writeToContentUri(context: Context, uri: Uri, illust: IllustsBean) {
        val tempFile = File.createTempFile("exif_tmp_", null, context.cacheDir)
        try {
            val opened = context.contentResolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output -> input.copyTo(output) }
                true
            } ?: false
            if (!opened) return

            val exif = ExifInterface(tempFile.absolutePath)
            applyExifAttributes(exif, illust)
            exif.saveAttributes()

            val keywords = collectKeywords(illust)
            injectXmpKeywords(tempFile.absolutePath, illust, keywords)

            context.contentResolver.openOutputStream(uri, "w")?.use { output ->
                tempFile.inputStream().use { input -> input.copyTo(output) }
                output.flush()
            }

            Timber.d("[EXIF] Written to content uri, keywords=%d", keywords.size)
        } catch (e: Exception) {
            Timber.e(e, "[EXIF] Failed to write to content uri %s", uri)
        } finally {
            tempFile.delete()
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  EXIF 标准字段
    // ════════════════════════════════════════════════════════════════

    private fun applyExifAttributes(exif: ExifInterface, illust: IllustsBean) {
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Pixiv-Shaft")

        val dateTime = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
        exif.setAttribute(ExifInterface.TAG_DATETIME, dateTime)

        if (illust.width > 0 && illust.height > 0) {
            exif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, illust.width.toString())
            exif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, illust.height.toString())
        }

        exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "pixiv ID: ${illust.id}")
        exif.setAttribute(ExifInterface.TAG_USER_COMMENT, "pixiv ID: ${illust.id}")

        val keywords = collectKeywords(illust)
        if (keywords.isNotEmpty()) {
            exif.setAttribute("XPKeywords", keywords.joinToString(";"))
        }
        illust.title?.let { if (it.isNotEmpty()) exif.setAttribute("XPTitle", it) }
        illust.user?.name?.let { if (it.isNotBlank()) exif.setAttribute("XPAuthor", it) }
    }

    // ════════════════════════════════════════════════════════════════
    //  XMP Keywords (dc:subject)
    // ════════════════════════════════════════════════════════════════

    /**
     * 收集关键词。使用「原文 | 翻译」格式，无翻译时仅写原文。
     * 标签内部可能已含括号（如「尼禄（鬼泣）」），故用竖线分隔更安全。
     * 仅包含 pixiv 标签，作者名和 pixiv ID 通过 EXIF 标准字段单独写入。
     */
    private fun collectKeywords(illust: IllustsBean): List<String> {
        val keywords = mutableListOf<String>()
        illust.tags?.forEach { tag ->
            if (tag == null) return@forEach
            val name = tag.name?.takeIf { it.isNotBlank() }
            val trans = tag.translated_name?.takeIf { it.isNotBlank() }
            val label = when {
                name != null && trans != null && name != trans -> "$name | $trans"
                name != null -> name
                trans != null -> trans
                else -> null
            }
            if (label != null) keywords.add(label)
        }
        return keywords
    }

    private fun injectXmpKeywords(filePath: String, illust: IllustsBean, keywords: List<String>) {
        val xmpPacket = buildXmpPacket(illust, keywords)
        when (detectImageFormat(filePath)) {
            ImageFormat.JPEG -> injectXmpToJpeg(filePath, xmpPacket)
            ImageFormat.PNG -> injectXmpToPng(filePath, xmpPacket)
            ImageFormat.WEBP, ImageFormat.UNKNOWN -> {}
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  XMP 数据包构建
    // ════════════════════════════════════════════════════════════════

    private fun buildXmpPacket(illust: IllustsBean, keywords: List<String>): String {
        val kwItems = keywords.joinToString("\n") { "      <rdf:li>${escapeXml(it)}</rdf:li>" }
        val title = illust.title ?: ""
        val artist = illust.user?.name ?: ""
        val pixivId = illust.id

        return buildString {
            append("<?xpacket begin='\uFEFF' id='W5M0MpCehiHzreSzNTczkc9d'?>\n")
            append("<x:xmpmeta xmlns:x='adobe:ns:meta/'>\n")
            append("<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'>\n")

            if (keywords.isNotEmpty()) {
                append("<rdf:Description xmlns:dc='http://purl.org/dc/elements/1.1/'>\n")
                append("  <dc:subject>\n")
                append("    <rdf:Bag>\n")
                append(kwItems)
                append("\n    </rdf:Bag>\n")
                append("  </dc:subject>\n")
                if (title.isNotEmpty()) {
                    append("  <dc:title>\n")
                    append("    <rdf:Alt>\n")
                    append("      <rdf:li xml:lang='x-default'>${escapeXml(title)}</rdf:li>\n")
                    append("    </rdf:Alt>\n")
                    append("  </dc:title>\n")
                }
                if (artist.isNotEmpty()) {
                    append("  <dc:creator>\n")
                    append("    <rdf:Seq>\n")
                    append("      <rdf:li>${escapeXml(artist)}</rdf:li>\n")
                    append("    </rdf:Seq>\n")
                    append("  </dc:creator>\n")
                }
                val desc = buildString {
                    append("pixiv ID: ").append(pixivId)
                    if (title.isNotEmpty()) append(" | Title: ").append(title)
                    if (artist.isNotEmpty()) append(" | Artist: ").append(artist)
                }
                append("  <dc:description>\n")
                append("    <rdf:Alt>\n")
                append("      <rdf:li xml:lang='x-default'>${escapeXml(desc)}</rdf:li>\n")
                append("    </rdf:Alt>\n")
                append("  </dc:description>\n")
                append("</rdf:Description>\n")
            } else {
                append("<rdf:Description xmlns:dc='http://purl.org/dc/elements/1.1/'>\n")
                if (title.isNotEmpty()) {
                    append("  <dc:title>\n")
                    append("    <rdf:Alt>\n")
                    append("      <rdf:li xml:lang='x-default'>${escapeXml(title)}</rdf:li>\n")
                    append("    </rdf:Alt>\n")
                    append("  </dc:title>\n")
                }
                if (artist.isNotEmpty()) {
                    append("  <dc:creator>\n")
                    append("    <rdf:Seq>\n")
                    append("      <rdf:li>${escapeXml(artist)}</rdf:li>\n")
                    append("    </rdf:Seq>\n")
                    append("  </dc:creator>\n")
                }
                val desc = buildString {
                    append("pixiv ID: ").append(pixivId)
                    if (title.isNotEmpty()) append(" | Title: ").append(title)
                    if (artist.isNotEmpty()) append(" | Artist: ").append(artist)
                }
                append("  <dc:description>\n")
                append("    <rdf:Alt>\n")
                append("      <rdf:li xml:lang='x-default'>${escapeXml(desc)}</rdf:li>\n")
                append("    </rdf:Alt>\n")
                append("  </dc:description>\n")
                append("</rdf:Description>\n")
            }

            if (artist.isNotEmpty()) {
                append("<rdf:Description xmlns:tiff='http://ns.adobe.com/tiff/1.0/'>\n")
                append("  <tiff:Artist>${escapeXml(artist)}</tiff:Artist>\n")
                append("  <tiff:Software>Pixiv-Shaft</tiff:Software>\n")
                append("</rdf:Description>\n")
            }

            append("<rdf:Description xmlns:xmp='http://ns.adobe.com/xap/1.0/'>\n")
            append("  <xmp:CreatorTool>Pixiv-Shaft</xmp:CreatorTool>\n")
            append("</rdf:Description>\n")

            append("</rdf:RDF>\n")
            append("</x:xmpmeta>\n")
            append("<?xpacket end='w'?>")
        }
    }

    private fun escapeXml(s: String): String {
        return s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    // ════════════════════════════════════════════════════════════════
    //  JPEG XMP 注入（APP1 段）
    // ════════════════════════════════════════════════════════════════

    private fun injectXmpToJpeg(filePath: String, xmpPacket: String) {
        val file = File(filePath)
        val bytes = file.readBytes()

        if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return

        val nsBytes = XMP_NAMESPACE.toByteArray(Charsets.ISO_8859_1)
        val xmpBytes = xmpPacket.toByteArray(Charsets.UTF_8)
        val segData = nsBytes + xmpBytes
        val segLen = 2 + segData.size
        val marker = byteArrayOf(0xFF.toByte(), 0xE1.toByte())
        val lengthBytes = byteArrayOf(
            ((segLen shr 8) and 0xFF).toByte(),
            (segLen and 0xFF).toByte()
        )

        var pos = 2
        var insertPos = 2
        var existingXmpStart = -1
        var existingXmpEnd = -1
        var foundExif = false

        while (pos < bytes.size - 3) {
            if (bytes[pos] != 0xFF.toByte()) break
            val markerByte = bytes[pos + 1].toInt() and 0xFF

            if (markerByte == 0xD8 || markerByte == 0xD9 ||
                (markerByte >= 0xD0 && markerByte <= 0xD7)
            ) {
                pos += 2
                continue
            }

            if (pos + 4 > bytes.size) break
            val sLen = ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                    (bytes[pos + 3].toInt() and 0xFF)
            val segStart = pos
            val segEnd = pos + 2 + sLen

            if (markerByte == 0xE1 && sLen > 30) {
                val ns = String(bytes, pos + 4, 28, Charsets.ISO_8859_1)
                if (ns == "http://ns.adobe.com/xap/1.0/") {
                    existingXmpStart = segStart
                    existingXmpEnd = segEnd
                }
            }

            if (markerByte == 0xDA) break

            if (markerByte == 0xE1 && !foundExif) {
                insertPos = segEnd
                foundExif = true
            } else if (!foundExif) {
                insertPos = segEnd
            }
            pos = segEnd
        }

        val output = ByteArrayOutputStream(bytes.size + segData.size + 10)
        if (existingXmpStart >= 0) {
            output.write(bytes, 0, existingXmpStart)
            output.write(marker)
            output.write(lengthBytes)
            output.write(segData)
            output.write(bytes, existingXmpEnd, bytes.size - existingXmpEnd)
        } else {
            output.write(bytes, 0, insertPos)
            output.write(marker)
            output.write(lengthBytes)
            output.write(segData)
            output.write(bytes, insertPos, bytes.size - insertPos)
        }

        file.writeBytes(output.toByteArray())
    }

    // ════════════════════════════════════════════════════════════════
    //  PNG XMP 注入（iTXt chunk）
    // ════════════════════════════════════════════════════════════════

    private fun injectXmpToPng(filePath: String, xmpPacket: String) {
        val file = File(filePath)
        val bytes = file.readBytes()

        val pngSig = byteArrayOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(),
            0x0D.toByte(), 0x0A.toByte(), 0x1A.toByte(), 0x0A.toByte())
        if (bytes.size < 8) return
        for (i in 0 until 8) {
            if (bytes[i] != pngSig[i]) return
        }

        var pos = 8
        var iendPos = -1
        var existingXmpStart = -1
        var existingXmpEnd = -1

        while (pos < bytes.size - 8) {
            val chunkLen = readInt32BE(bytes, pos)
            if (pos + 12 + chunkLen > bytes.size) break

            val chunkType = String(bytes, pos + 4, 4, Charsets.ISO_8859_1)
            val chunkStart = pos
            val chunkEnd = pos + 12 + chunkLen

            if (chunkType == "iTXt" && chunkLen > 20) {
                val kw = String(bytes, pos + 8, 17, Charsets.ISO_8859_1)
                if (kw == PNG_XMP_KEYWORD) {
                    existingXmpStart = chunkStart
                    existingXmpEnd = chunkEnd
                }
            }

            if (chunkType == "IEND") {
                iendPos = chunkStart
                break
            }

            pos = chunkEnd
        }

        if (iendPos < 0) return

        val keywordBytes = PNG_XMP_KEYWORD.toByteArray(Charsets.ISO_8859_1)
        val xmpBytes = xmpPacket.toByteArray(Charsets.UTF_8)

        val chunkData = ByteArrayOutputStream()
        chunkData.write(keywordBytes)
        chunkData.write(0)
        chunkData.write(0)
        chunkData.write(0)
        chunkData.write(0)
        chunkData.write(0)
        chunkData.write(xmpBytes)
        val chunkDataBytes = chunkData.toByteArray()

        val crcInput = "iTXt".toByteArray(Charsets.ISO_8859_1) + chunkDataBytes
        val crc = CRC32()
        crc.update(crcInput)
        val crcValue = crc.value

        val chunkOutput = ByteArrayOutputStream()
        chunkOutput.write(int32BE(chunkDataBytes.size))
        chunkOutput.write("iTXt".toByteArray(Charsets.ISO_8859_1))
        chunkOutput.write(chunkDataBytes)
        chunkOutput.write(int32BE(crcValue.toInt()))
        val newChunk = chunkOutput.toByteArray()

        val output = ByteArrayOutputStream(bytes.size + newChunk.size + 10)
        if (existingXmpStart >= 0) {
            output.write(bytes, 0, existingXmpStart)
            output.write(newChunk)
            output.write(bytes, existingXmpEnd, bytes.size - existingXmpEnd)
        } else {
            output.write(bytes, 0, iendPos)
            output.write(newChunk)
            output.write(bytes, iendPos, bytes.size - iendPos)
        }

        file.writeBytes(output.toByteArray())
    }

    private fun readInt32BE(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
    }

    private fun int32BE(value: Int): ByteArray {
        return byteArrayOf(
            ((value shr 24) and 0xFF).toByte(),
            ((value shr 16) and 0xFF).toByte(),
            ((value shr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte()
        )
    }
}
