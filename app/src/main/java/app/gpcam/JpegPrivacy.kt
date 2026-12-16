package app.gpcam

import java.io.ByteArrayOutputStream

/**
 * Zero-leak metadata cleaner for camera JPEGs, Ultra HDR included.
 *
 * Rebuilds the file from its segments with a whitelist instead of deleting known tags:
 * - primary image: a fresh minimal EXIF holding only Orientation, the Ultra HDR XMP (hdrgm), MPF (image directory), ICC
 *   profile, ISO 21496-1 gain map metadata, and the image data;
 * - each secondary image (the gain map): the same whitelist without EXIF. Everything else (HAL EXIF with
 *   make/model/time/exposure/thumbnail, MakerNote, other XMP, comments, unknown APPn) is dropped. MPF offsets/sizes and
 *   the XMP Item:Length values are recomputed so the gain map still resolves after the primary changed size.
 *
 * Throws on anything it cannot parse: the caller must not save the raw bytes then.
 */
object JpegPrivacy {

    class Result(val bytes: ByteArray, val images: Int, val keptSegments: List<String>, val orientation: Int) {
        /** An Ultra HDR photo: a second image described as a gain map (Adobe XMP or ISO 21496-1). */
        val hasGainmap
            get() = images >= 2 && keptSegments.any { it == "gainmap:xmp-hdrgm" || it == "gainmap:iso21496" }
    }

    private const val SOI = 0xD8
    private const val EOI = 0xD9
    private const val SOS = 0xDA
    private const val APP1 = 0xE1
    private const val APP2 = 0xE2

    private val XMP_ID = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)
    private val EXIF_ID = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
    private val MPF_ID = "MPF\u0000".toByteArray(Charsets.ISO_8859_1)
    private val ICC_ID = "ICC_PROFILE\u0000".toByteArray(Charsets.ISO_8859_1)
    private val ISO_GAINMAP_ID = "urn:iso:std:iso:ts:21496:-1\u0000".toByteArray(Charsets.ISO_8859_1)

    /** A header segment (before the first SOS): marker + payload without the length field. */
    private class Segment(val marker: Int, val payload: ByteArray) {
        fun startsWith(id: ByteArray) = payload.size >= id.size && id.indices.all { payload[it] == id[it] }

        val isXmp
            get() = marker == APP1 && startsWith(XMP_ID)

        val isExif
            get() = marker == APP1 && startsWith(EXIF_ID)

        val isMpf
            get() = marker == APP2 && startsWith(MPF_ID)

        val isIcc
            get() = marker == APP2 && startsWith(ICC_ID)

        val isIsoGainMap
            get() = marker == APP2 && startsWith(ISO_GAINMAP_ID)

        val isHdrgmXmp
            get() = isXmp && String(payload, Charsets.ISO_8859_1).contains("hdrgm")

        val isAppOrComment
            get() = marker in 0xE0..0xEF || marker == 0xFE
    }

    /** One parsed JPEG: header segments, then the raw bytes from the first SOS through EOI. */
    private class Image(val start: Int, val end: Int, val headers: List<Segment>, val scan: ByteArray)

    /**
     * @param fallbackRotation rotation in degrees from CameraX, used only when the camera's own EXIF has no Orientation
     *   tag.
     */
    fun clean(input: ByteArray, fallbackRotation: Int): Result {
        val primary = parseImage(input, 0)
        val exif = primary.headers.firstOrNull { it.isExif }
        val orientation = exif?.let { readExifOrientation(it.payload) } ?: rotationToOrientation(fallbackRotation)

        // Secondary images: located through the original MPF directory.
        val mpf = primary.headers.firstOrNull { it.isMpf }
        val secondaries = mutableListOf<Image>()
        if (mpf != null) {
            val tiffAbs = segmentPayloadOffset(input, primary, mpf) + MPF_ID.size
            val entries = MpfEntries.read(mpf.payload, MPF_ID.size)
            for (i in 1 until entries.count) {
                val at = tiffAbs + entries.offset(i)
                require(at > 0 && at + 4 <= input.size) { "MPF entry $i out of range" }
                secondaries += parseImage(input, at)
            }
        } else {
            // No MPF: a trailing image would be undescribed. Refuse instead of guessing.
            require(primary.end == input.size || input.drop(primary.end).all { it == 0.toByte() }) {
                "trailing data after primary image without MPF"
            }
        }

        val kept = mutableListOf<String>()
        val cleanSecondaries = secondaries.map { img ->
            buildImage(
                img.headers
                    .filter { keepSecondary(it) }
                    .map { if (it.isHdrgmXmp) Segment(it.marker, dropXmpNote(it.payload)) else it }
                    .onEach { kept += "gainmap:" + describe(it) },
                img.scan,
                null,
            )
        }

        var primaryHeaders = primary.headers.filter { keepPrimary(it) }
        // Extended XMP segments are dropped above, so their pointer (xmpNote, Pixel Night output) goes too.
        primaryHeaders = primaryHeaders.map { if (it.isHdrgmXmp) Segment(it.marker, dropXmpNote(it.payload)) else it }
        (primaryHeaders +
                secondaries
                    .flatMap { it.headers }
                    .map { if (it.isHdrgmXmp) Segment(it.marker, dropXmpNote(it.payload)) else it })
            .filter { it.isHdrgmXmp }
            .forEach { requireStructureOnlyXmp(it.payload) }
        if (cleanSecondaries.isNotEmpty()) {
            primaryHeaders = primaryHeaders.map { seg ->
                if (seg.isHdrgmXmp)
                    Segment(seg.marker, rewriteItemLengths(seg.payload, cleanSecondaries.map { it.size }))
                else seg
            }
        }
        primaryHeaders.forEach { kept += "primary:" + describe(it) }

        val minimalExif = Segment(APP1, minimalExifPayload(orientation))
        val mpfIndex = IntArray(1) { -1 }
        val cleanPrimary = buildImage(listOf(minimalExif) + primaryHeaders, primary.scan, mpfIndex)

        if (mpfIndex[0] >= 0) {
            val tiffStart = mpfIndex[0] + MPF_ID.size
            val entries = MpfEntries.read(cleanPrimary, tiffStart)
            require(entries.count == 1 + cleanSecondaries.size) {
                "MPF count ${entries.count} != images ${1 + cleanSecondaries.size}"
            }
            entries.write(cleanPrimary, 0, cleanPrimary.size, 0)
            var pos = cleanPrimary.size
            cleanSecondaries.forEachIndexed { i, sec ->
                entries.write(cleanPrimary, i + 1, sec.size, pos - tiffStart)
                pos += sec.size
            }
        }

        val out = ByteArrayOutputStream(input.size)
        out.write(cleanPrimary)
        cleanSecondaries.forEach { out.write(it) }
        return Result(out.toByteArray(), 1 + cleanSecondaries.size, kept, orientation)
    }

    private fun keepPrimary(s: Segment) = !s.isAppOrComment || s.isHdrgmXmp || s.isMpf || s.isIcc || s.isIsoGainMap

    private fun keepSecondary(s: Segment) = !s.isAppOrComment || s.isHdrgmXmp || s.isIcc || s.isIsoGainMap

    private fun describe(s: Segment): String =
        when {
            s.isHdrgmXmp -> "xmp-hdrgm"
            s.isMpf -> "mpf"
            s.isIcc -> "icc"
            s.isIsoGainMap -> "iso21496"
            else -> "m%02X".format(s.marker)
        }

    // ---------------------------------------------------------------- parsing

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun u16be(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)

    private fun parseImage(b: ByteArray, start: Int): Image {
        require(u8(b, start) == 0xFF && u8(b, start + 1) == SOI) { "no SOI at $start" }
        var p = start + 2
        val headers = mutableListOf<Segment>()
        while (true) {
            require(p + 4 <= b.size) { "truncated header at $p" }
            require(u8(b, p) == 0xFF) { "expected marker at $p" }
            while (u8(b, p + 1) == 0xFF) p++ // fill bytes
            val marker = u8(b, p + 1)
            if (marker == SOS) break
            require(marker != EOI && marker !in 0xD0..0xD7 && marker != 0x01) {
                "unexpected marker %02X".format(marker)
            }
            val len = u16be(b, p + 2)
            require(len >= 2 && p + 2 + len <= b.size) { "bad segment length at $p" }
            headers += Segment(marker, b.copyOfRange(p + 4, p + 2 + len))
            p += 2 + len
        }
        val scanStart = p
        val end = findEoi(b, scanStart)
        return Image(start, end, headers, b.copyOfRange(scanStart, end))
    }

    /** Walks SOS/entropy data (and any later DHT/SOS of a progressive JPEG) to just past EOI. */
    private fun findEoi(b: ByteArray, from: Int): Int {
        var p = from
        while (p + 1 < b.size) {
            if (u8(b, p) != 0xFF) {
                p++
                continue
            }
            val m = u8(b, p + 1)
            when {
                m == 0x00 || m in 0xD0..0xD7 || m == 0xFF -> p += if (m == 0xFF) 1 else 2
                m == EOI -> return p + 2
                else -> { // marker segment with length (SOS, DHT, DQT, DRI, ...)
                    require(p + 4 <= b.size) { "truncated scan segment" }
                    p += 2 + u16be(b, p + 2)
                }
            }
        }
        throw IllegalArgumentException("no EOI")
    }

    /** Absolute offset of a header segment's payload inside the original file. */
    private fun segmentPayloadOffset(b: ByteArray, img: Image, target: Segment): Int {
        var p = img.start + 2
        for (s in img.headers) {
            while (u8(b, p + 1) == 0xFF) p++
            if (s === target) return p + 4
            p += 2 + u16be(b, p + 2)
        }
        error("segment not found")
    }

    private fun buildImage(headers: List<Segment>, scan: ByteArray, mpfPayloadAt: IntArray?): ByteArray {
        val out = ByteArrayOutputStream(scan.size + 65536)
        out.write(0xFF)
        out.write(SOI)
        for (s in headers) {
            val len = s.payload.size + 2
            require(len <= 0xFFFF) { "segment too large" }
            out.write(0xFF)
            out.write(s.marker)
            out.write(len shr 8)
            out.write(len and 0xFF)
            if (mpfPayloadAt != null && s.isMpf) mpfPayloadAt[0] = out.size()
            out.write(s.payload)
        }
        out.write(scan)
        return out.toByteArray()
    }

    // ---------------------------------------------------------------- EXIF

    private fun rotationToOrientation(deg: Int) =
        when (((deg % 360) + 360) % 360) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }

    /** Orientation (tag 0x0112) from IFD0 of an EXIF APP1 payload, or null. */
    private fun readExifOrientation(payload: ByteArray): Int? = runCatching {
        val t = EXIF_ID.size
        val tiff = Tiff(payload, t)
        val ifd0 = t + tiff.u32(t + 4)
        val n = tiff.u16(ifd0)
        for (i in 0 until n) {
            val e = ifd0 + 2 + i * 12
            if (tiff.u16(e) == 0x0112) return@runCatching tiff.u16(e + 8).takeIf { it in 1..8 }
        }
        null
    }
        .getOrNull()

    /** "Exif\0\0" + big-endian TIFF with one IFD holding only Orientation. */
    private fun minimalExifPayload(orientation: Int): ByteArray =
        byteArrayOf(
            'E'.code.toByte(),
            'x'.code.toByte(),
            'i'.code.toByte(),
            'f'.code.toByte(),
            0,
            0,
            'M'.code.toByte(),
            'M'.code.toByte(),
            0,
            0x2A,
            0,
            0,
            0,
            8,
            0,
            1, // one entry
            0x01,
            0x12,
            0,
            3,
            0,
            0,
            0,
            1,
            0,
            orientation.toByte(),
            0,
            0,
            0,
            0,
            0,
            0, // no next IFD
        )

    private class Tiff(val b: ByteArray, val start: Int) {
        val little = b[start] == 'I'.code.toByte()

        init {
            require((b[start] == b[start + 1]) && (little || b[start] == 'M'.code.toByte())) { "bad TIFF header" }
        }

        fun u16(i: Int): Int {
            val a = b[i].toInt() and 0xFF
            val c = b[i + 1].toInt() and 0xFF
            return if (little) a or (c shl 8) else (a shl 8) or c
        }

        fun u32(i: Int): Int = if (little) u16(i) or (u16(i + 2) shl 16) else (u16(i) shl 16) or u16(i + 2)

        fun put32(i: Int, v: Int) {
            if (little) {
                for (k in 0..3) b[i + k] = (v ushr (8 * k)).toByte()
            } else {
                for (k in 0..3) b[i + k] = (v ushr (24 - 8 * k)).toByte()
            }
        }
    }

    // ---------------------------------------------------------------- MPF

    /** The MP Entry table (tag 0xB002) of an MPF TIFF block starting at [tiffStart] in [b]. */
    private class MpfEntries private constructor(private val tiff: Tiff, private val table: Int, val count: Int) {
        fun offset(i: Int) = tiff.u32(table + i * 16 + 8)

        fun write(target: ByteArray, i: Int, size: Int, offset: Int) {
            require(target === tiff.b) { "MPF table belongs to another buffer" }
            tiff.put32(table + i * 16 + 4, size)
            tiff.put32(table + i * 16 + 8, offset)
        }

        companion object {
            fun read(b: ByteArray, tiffStart: Int): MpfEntries {
                val tiff = Tiff(b, tiffStart)
                val ifd = tiffStart + tiff.u32(tiffStart + 4)
                val n = tiff.u16(ifd)
                for (i in 0 until n) {
                    val e = ifd + 2 + i * 12
                    if (tiff.u16(e) == 0xB002) {
                        val bytes = tiff.u32(e + 4)
                        require(bytes % 16 == 0 && bytes > 0) { "bad MP entry size" }
                        val table = tiffStart + tiff.u32(e + 8)
                        require(table + bytes <= b.size) { "MP entry table out of range" }
                        return MpfEntries(tiff, table, bytes / 16)
                    }
                }
                throw IllegalArgumentException("MPF without MP Entry")
            }
        }
    }

    // ---------------------------------------------------------------- XMP

    /** Namespaces allowed in a kept XMP block: pure Ultra HDR image structure, nothing else. */
    private val XMP_NAMESPACES = setOf("x", "rdf", "hdrgm", "Container", "Item")
    private val XMP_PREFIX = Regex("""\b([A-Za-z][\w.-]*):[A-Za-z]""")

    /** Refuses (throws) if the XMP uses any prefix outside the whitelist, e.g. GCamera or xmpNote. */
    private fun requireStructureOnlyXmp(payload: ByteArray) {
        val xml = String(payload, XMP_ID.size, payload.size - XMP_ID.size, Charsets.UTF_8)
        val tags =
            Regex("""<[^>]*>""").findAll(xml).joinToString(" ") { it.value.replace(Regex(""""[^"]*""""), "\"\"") }
        val used = XMP_PREFIX.findAll(tags).map { it.groupValues[1] }.toSet() - "xmlns"
        val declared = Regex("""xmlns:(\w+)""").findAll(xml).map { it.groupValues[1] }.toSet()
        val extra = (used + declared) - XMP_NAMESPACES
        require(extra.isEmpty()) { "XMP has non-image fields: $extra" }
    }

    /** Removes the extended-XMP pointer (xmpNote:HasExtendedXMP and its namespace) from an XMP block. */
    private fun dropXmpNote(payload: ByteArray): ByteArray {
        val head = XMP_ID.size
        val xml = String(payload, head, payload.size - head, Charsets.UTF_8)
        val out =
            xml.replace(Regex("""\s+xmlns:xmpNote\s*=\s*"[^"]*""""), "")
                .replace(Regex("""\s+xmpNote:HasExtendedXMP\s*=\s*"[^"]*""""), "")
                .replace(Regex("""<xmpNote:HasExtendedXMP>[^<]*</xmpNote:HasExtendedXMP>"""), "")
        return if (out == xml) payload else payload.copyOfRange(0, head) + out.toByteArray(Charsets.UTF_8)
    }

    private val ITEM_LENGTH = Regex("""(Item:Length\s*=\s*")(\d+)(")|(<Item:Length>)(\d+)(</Item:Length>)""")

    /** Sets the gain map Item:Length values (in container order) to the cleaned image sizes. */
    private fun rewriteItemLengths(payload: ByteArray, sizes: List<Int>): ByteArray {
        val head = XMP_ID.size
        val xml = String(payload, head, payload.size - head, Charsets.UTF_8)
        val matches = ITEM_LENGTH.findAll(xml).toList()
        if (matches.isEmpty()) return payload
        require(matches.size == sizes.size) { "XMP lists ${matches.size} items, file has ${sizes.size}" }
        var i = 0
        val fixed =
            ITEM_LENGTH.replace(xml) { m ->
                val v = sizes[i++].toString()
                if (m.groups[1] != null) m.groupValues[1] + v + m.groupValues[3]
                else m.groupValues[4] + v + m.groupValues[6]
            }
        return payload.copyOfRange(0, head) + fixed.toByteArray(Charsets.UTF_8)
    }
}
