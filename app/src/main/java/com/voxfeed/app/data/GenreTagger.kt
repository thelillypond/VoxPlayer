package com.voxfeed.app.data

import android.util.Log
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Writes the embedded GENRE tag of a media file, always via a temp file in the same directory that is
 * fsync'd and then atomically renamed over the original. The original is never modified in place, so a crash
 * or interruption leaves either the old file or the new one, never a half-written file.
 *
 *  mp3 -> ID3v2.3/2.4 TCON      flac -> Vorbis comment GENRE      ogg/oga/opus -> Vorbis/Opus comment GENRE
 *  m4a/mp4 -> ©gen atom         webm/mkv -> Matroska Tags/SimpleTag GENRE
 * Unsupported layouts (ID3v2.2, WAV, unusual containers) are reported as UNSUPPORTED and left untouched.
 */
object GenreTagger {
    private const val TAG = "GenreTagger"
    private val L1 = Charsets.ISO_8859_1

    enum class Outcome { WRITTEN, UNCHANGED, UNSUPPORTED }

    /** [genre] null/blank removes the tag. Throws IOException on real I/O failure (original stays intact). */
    @Throws(IOException::class)
    fun writeGenre(file: File, genre: String?): Outcome {
        val g = genre?.takeIf { it.isNotBlank() }
        val dir = file.absoluteFile.parentFile ?: throw IOException("no parent directory")
        val tmp = File(dir, ".${file.name}.genre.tmp")
        tmp.delete()
        try {
            val outcome: Outcome = try {
                when (file.extension.lowercase()) {
                    "mp3" -> viaStream(file, tmp) { mp3(file, it, g) }
                    "flac" -> viaStream(file, tmp) { flac(file, it, g) }
                    "ogg", "oga", "opus" -> viaStream(file, tmp) { ogg(file, it, g) }
                    "m4a", "mp4" -> viaStream(file, tmp) { Mp4Tagger.setGenre(file, it, g) }
                    "webm", "mkv" -> webm(file, tmp, g)
                    else -> Outcome.UNSUPPORTED
                }
            } catch (e: RuntimeException) { // malformed / unexpected structure: leave file alone
                Log.w(TAG, "Unsupported layout in ${file.name}", e)
                Outcome.UNSUPPORTED
            }
            if (outcome != Outcome.WRITTEN) return outcome
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                throw IOException("atomic rename not supported here; file left unchanged", e)
            }
            return Outcome.WRITTEN
        } finally {
            tmp.delete() // no-op after a successful move
        }
    }

    private fun viaStream(src: File, tmp: File, body: (OutputStream) -> Boolean): Outcome {
        val ok = FileOutputStream(tmp).use { fos ->
            val bos = BufferedOutputStream(fos, 64 * 1024)
            val r = body(bos)
            bos.flush(); fos.fd.sync()
            r
        }
        return if (ok) Outcome.WRITTEN else Outcome.UNSUPPORTED
    }

    private fun copyRange(raf: RandomAccessFile, from: Long, out: OutputStream) {
        raf.seek(from)
        val buf = ByteArray(64 * 1024)
        while (true) { val n = raf.read(buf); if (n < 0) break; out.write(buf, 0, n) }
    }

    // ------------------------------------------------------------------ MP3 / ID3v2

    private fun synchsafe(b: ByteArray, o: Int): Int {
        var v = 0
        for (i in 0 until 4) { val x = b[o + i].toInt(); if ((x and 0x80) != 0) return -1; v = (v shl 7) or x }
        return v
    }
    private fun synchsafeBytes(v: Int) = byteArrayOf((v shr 21 and 0x7F).toByte(), (v shr 14 and 0x7F).toByte(), (v shr 7 and 0x7F).toByte(), (v and 0x7F).toByte())

    private fun mp3(src: File, out: OutputStream, genre: String?): Boolean = RandomAccessFile(src, "r").use { raf ->
        val len = raf.length()
        var ver = 4
        var audioStart = 0L
        val kept = ByteArrayOutputStream()
        val head = ByteArray(10)
        if (len >= 10) raf.readFully(head)
        if (len >= 10 && String(head, 0, 3, L1) == "ID3") {
            ver = head[3].toInt()
            if (ver != 3 && ver != 4) return false           // v2.2 not supported
            if ((head[5].toInt() and 0xF0) != 0) return false  // unsync / extended header / footer: don't risk it
            val size = synchsafe(head, 6)
            if (size < 0 || size > 16 * 1024 * 1024 || 10L + size > len) return false
            val body = ByteArray(size).also { raf.readFully(it) }
            var p = 0
            while (p + 10 <= size) {
                if (body[p] == 0.toByte()) break // padding
                val id = String(body, p, 4, L1)
                val fs = if (ver == 4) synchsafe(body, p + 4) else ByteBuffer.wrap(body, p + 4, 4).int
                if (fs < 0 || p + 10 + fs > size) return false
                if (id != "TCON") kept.write(body, p, 10 + fs)
                p += 10 + fs
            }
            audioStart = 10L + size
        }
        val tcon = ByteArrayOutputStream()
        if (genre != null) {
            val payload = ByteArrayOutputStream()
            if (ver == 4) { payload.write(3); payload.write(genre.toByteArray(Charsets.UTF_8)) }
            else if (genre.all { it.code < 256 }) { payload.write(0); payload.write(genre.toByteArray(L1)) }
            else { payload.write(1); payload.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte())); payload.write(genre.toByteArray(Charsets.UTF_16LE)) }
            val pb = payload.toByteArray()
            tcon.write("TCON".toByteArray(L1))
            tcon.write(if (ver == 4) synchsafeBytes(pb.size) else ByteBuffer.allocate(4).putInt(pb.size).array())
            tcon.write(byteArrayOf(0, 0))
            tcon.write(pb)
        }
        val total = kept.size() + tcon.size()
        if (total >= (1 shl 28)) return false
        if (total > 0) {
            out.write("ID3".toByteArray(L1)); out.write(ver); out.write(0); out.write(0)
            out.write(synchsafeBytes(total))
            kept.writeTo(out); tcon.writeTo(out)
        }
        copyRange(raf, audioStart, out)
        true
    }

    // ------------------------------------------------------------------ Vorbis comments (FLAC / Ogg)

    private fun le32(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private class Comments(val vendor: ByteArray, val entries: List<ByteArray>, val end: Int)

    private fun parseComments(b: ByteArray, off: Int): Comments {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var p = off
        val vl = bb.getInt(p); p += 4
        require(vl >= 0 && p + vl <= b.size)
        val vendor = b.copyOfRange(p, p + vl); p += vl
        val n = bb.getInt(p); p += 4
        require(n >= 0)
        val list = ArrayList<ByteArray>()
        repeat(n) {
            val l = bb.getInt(p); p += 4
            require(l >= 0 && p + l <= b.size)
            list += b.copyOfRange(p, p + l); p += l
        }
        return Comments(vendor, list, p)
    }

    private fun buildComments(vendor: ByteArray, entries: List<ByteArray>): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(le32(vendor.size)); o.write(vendor); o.write(le32(entries.size))
        entries.forEach { o.write(le32(it.size)); o.write(it) }
        return o.toByteArray()
    }

    private fun withGenre(c: Comments, genre: String?): ByteArray {
        val e = c.entries.filterNot { String(it, Charsets.UTF_8).startsWith("genre=", ignoreCase = true) }.toMutableList()
        if (genre != null) e += "GENRE=$genre".toByteArray(Charsets.UTF_8)
        return buildComments(c.vendor, e)
    }

    // ------------------------------------------------------------------ FLAC

    private fun flac(src: File, out: OutputStream, genre: String?): Boolean = RandomAccessFile(src, "r").use { raf ->
        if (raf.length() < 8) return false
        val m = ByteArray(4).also { raf.readFully(it) }
        if (String(m, L1) != "fLaC") return false
        val blocks = ArrayList<Pair<Int, ByteArray>>()
        while (true) {
            val h = raf.read(); if (h < 0) return false
            val len = (raf.read() shl 16) or (raf.read() shl 8) or raf.read()
            if (raf.filePointer + len > raf.length()) return false
            val b = ByteArray(len).also { raf.readFully(it) }
            blocks += (h and 0x7F) to b
            if ((h and 0x80) != 0) break
        }
        val audioStart = raf.filePointer
        var found = false
        val outBlocks = blocks.map { (t, b) ->
            if (t == 4 && !found) { found = true; 4 to withGenre(parseComments(b, 0), genre) } else t to b
        }.toMutableList()
        if (!found && genre != null) {
            outBlocks.add(minOf(1, outBlocks.size), 4 to withGenre(Comments("VoxPlayer".toByteArray(), emptyList(), 0), genre))
        }
        if (outBlocks.any { it.second.size >= (1 shl 24) }) return false
        out.write("fLaC".toByteArray(L1))
        outBlocks.forEachIndexed { i, (t, b) ->
            out.write(t or (if (i == outBlocks.lastIndex) 0x80 else 0))
            out.write(b.size shr 16 and 0xFF); out.write(b.size shr 8 and 0xFF); out.write(b.size and 0xFF)
            out.write(b)
        }
        copyRange(raf, audioStart, out)
        true
    }

    // ------------------------------------------------------------------ Ogg (Vorbis / Opus)

    private val crcTable = IntArray(256) { i ->
        var r = i shl 24
        repeat(8) { r = if (r < 0) (r shl 1) xor 0x04C11DB7 else r shl 1 }
        r
    }

    private class OggPage(val flags: Int, val granule: Long, val serial: Int, val seq: Int, val lacing: ByteArray, val data: ByteArray)

    private fun readPage(raf: RandomAccessFile): OggPage? {
        if (raf.filePointer + 27 > raf.length()) return null
        val h = ByteArray(27).also { raf.readFully(it) }
        check(String(h, 0, 4, L1) == "OggS" && h[4] == 0.toByte())
        val bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val lacing = ByteArray(h[26].toInt() and 0xFF).also { raf.readFully(it) }
        val data = ByteArray(lacing.sumOf { it.toInt() and 0xFF }).also { raf.readFully(it) }
        return OggPage(h[5].toInt() and 0xFF, bb.getLong(6), bb.getInt(14), bb.getInt(18), lacing, data)
    }

    private fun pageBytes(p: OggPage, seq: Int, flags: Int = p.flags): ByteArray {
        val b = ByteBuffer.allocate(27 + p.lacing.size + p.data.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("OggS".toByteArray(L1)).put(0).put(flags.toByte()).putLong(p.granule).putInt(p.serial).putInt(seq).putInt(0)
        b.put(p.lacing.size.toByte()).put(p.lacing).put(p.data)
        val a = b.array()
        var crc = 0
        for (x in a) crc = (crc shl 8) xor crcTable[((crc ushr 24) and 0xFF) xor (x.toInt() and 0xFF)]
        b.putInt(22, crc)
        return a
    }

    private fun ogg(src: File, out: OutputStream, genre: String?): Boolean = RandomAccessFile(src, "r").use { raf ->
        val first = readPage(raf) ?: return false
        val d = first.data
        val vorbis = d.size > 7 && d[0] == 1.toByte() && String(d, 1, 6, L1) == "vorbis"
        val opus = d.size >= 8 && String(d, 0, 8, L1) == "OpusHead"
        if (!vorbis && !opus) return false
        if ((first.flags and 2) == 0 || first.lacing.size != 1 || (first.lacing[0].toInt() and 0xFF) == 255) return false
        val need = if (vorbis) 3 else 2

        val packets = ArrayList<ByteArray>().apply { add(d) }
        val cur = ByteArrayOutputStream()
        var lastSeq = first.seq
        while (packets.size < need) {
            val p = readPage(raf) ?: return false
            if (p.serial != first.serial) return false
            var off = 0
            for (l in p.lacing) {
                val n = l.toInt() and 0xFF
                cur.write(p.data, off, n); off += n
                if (n < 255) { packets += cur.toByteArray(); cur.reset(); if (packets.size > need) return false }
            }
            lastSeq = p.seq
        }
        if (cur.size() != 0) return false
        val headerEnd = raf.filePointer

        val prefix = if (vorbis) byteArrayOf(3) + "vorbis".toByteArray(L1) else "OpusTags".toByteArray(L1)
        val oldC = packets[1]
        if (oldC.size < prefix.size || !oldC.copyOfRange(0, prefix.size).contentEquals(prefix)) return false
        val c = parseComments(oldC, prefix.size)
        packets[1] = prefix + withGenre(c, genre) + (if (vorbis) byteArrayOf(1) else ByteArray(0))

        // Re-paginate packets 1..need-1 after the untouched identification page.
        val segs = ArrayList<Int>()
        val blob = ByteArrayOutputStream()
        for (pk in packets.drop(1)) {
            var o = 0
            while (pk.size - o >= 255) { segs += 255; o += 255 }
            segs += pk.size - o
            blob.write(pk)
        }
        val all = blob.toByteArray()
        out.write(pageBytes(first, first.seq))
        var idx = 0; var dataOff = 0; var seq = first.seq + 1
        while (idx < segs.size) {
            val n = minOf(255, segs.size - idx)
            val chunk = segs.subList(idx, idx + n)
            val dl = chunk.sum()
            val flags = if (idx > 0 && segs[idx - 1] == 255) 1 else 0
            val granule = if (segs[idx + n - 1] == 255) -1L else 0L
            val pg = OggPage(flags, granule, first.serial, seq, ByteArray(n) { chunk[it].toByte() }, all.copyOfRange(dataOff, dataOff + dl))
            out.write(pageBytes(pg, seq))
            idx += n; dataOff += dl; seq++
        }
        val delta = (seq - 1) - lastSeq
        raf.seek(headerEnd)
        if (delta == 0) {
            copyRange(raf, headerEnd, out)
        } else {
            while (true) {
                val pg = readPage(raf) ?: break
                val shift = pg.serial == first.serial && (pg.flags and 2) == 0
                out.write(pageBytes(pg, if (shift) pg.seq + delta else pg.seq))
            }
            if (raf.filePointer < raf.length()) copyRange(raf, raf.filePointer, out)
        }
        true
    }

    // ------------------------------------------------------------------ Matroska / WebM

    private const val ID_SEGMENT = 0x18538067L
    private const val ID_TAGS = 0x1254C367L
    private const val ID_TAG = 0x7373L
    private const val ID_TARGETS = 0x63C0L
    private const val ID_SIMPLETAG = 0x67C8L
    private const val ID_TAGNAME = 0x45A3L
    private const val ID_TAGSTRING = 0x4487L
    private const val ID_VOID = 0xECL
    private val UID_IDS = setOf(0x63C5L, 0x63C9L, 0x63C4L, 0x63C6L)

    private class El(val id: Long, val start: Int, val ps: Int, val size: Long) { val end: Int get() = (ps + size).toInt() }

    private fun vintLen(b: Int): Int = Integer.numberOfLeadingZeros(b and 0xFF) - 23

    private fun readEl(b: ByteArray, pos: Int): El {
        val b0 = b[pos].toInt() and 0xFF
        val idLen = vintLen(b0); require(idLen in 1..4)
        var id = 0L
        for (i in 0 until idLen) id = (id shl 8) or (b[pos + i].toLong() and 0xFF)
        val sp = pos + idLen
        val s0 = b[sp].toInt() and 0xFF
        val sLen = vintLen(s0); require(sLen in 1..8)
        val mask = 0xFF shr sLen
        var v = (s0 and mask).toLong(); var ones = (s0 and mask) == mask
        for (i in 1 until sLen) { val x = b[sp + i].toInt() and 0xFF; if (x != 0xFF) ones = false; v = (v shl 8) or x.toLong() }
        return El(id, pos, sp + sLen, if (ones) -1 else v)
    }

    private fun elems(b: ByteArray, from: Int, to: Int): List<El> {
        val r = ArrayList<El>(); var p = from
        while (p < to) { val e = readEl(b, p); require(e.size >= 0 && e.end <= to); r += e; p = e.end }
        return r
    }

    private fun sizeVint(n: Long, width: Int = 0): ByteArray {
        val w = if (width > 0) width else (1..8).first { n <= (1L shl 7 * it) - 2 }
        require(n <= (1L shl 7 * w) - 2)
        val v = n or (1L shl 7 * w)
        return ByteArray(w) { (v shr 8 * (w - 1 - it)).toByte() }
    }

    private fun elem(id: Long, payload: ByteArray): ByteArray {
        var n = 1; while (n < 4 && (id shr 8 * n) != 0L) n++
        val idb = ByteArray(n) { (id shr 8 * (n - 1 - it)).toByte() }
        return idb + sizeVint(payload.size.toLong()) + payload
    }

    private fun voidBytes(total: Int): ByteArray {
        val w = (1..8).first { total - 1 - it >= 0 && (total - 1 - it).toLong() <= (1L shl 7 * it) - 2 }
        return byteArrayOf(ID_VOID.toByte()) + sizeVint((total - 1 - w).toLong(), w) + ByteArray(total - 1 - w)
    }

    private fun isGenreSimpleTag(b: ByteArray, e: El): Boolean {
        val name = elems(b, e.ps, e.end).firstOrNull { it.id == ID_TAGNAME } ?: return false
        return String(b, name.ps, name.end - name.ps, Charsets.UTF_8).trim('\u0000').equals("GENRE", ignoreCase = true)
    }

    private fun newTags(old: ByteArray?, genre: String?): ByteArray? {
        val simple = genre?.let {
            elem(ID_SIMPLETAG, elem(ID_TAGNAME, "GENRE".toByteArray()) + elem(ID_TAGSTRING, it.toByteArray(Charsets.UTF_8)))
        }
        val out = ArrayList<ByteArray>()
        var placed = false
        if (old != null) {
            for (e in elems(old, 0, old.size)) {
                val raw = old.copyOfRange(e.start, e.end)
                if (e.id != ID_TAG) { out += raw; continue }
                val kids = elems(old, e.ps, e.end)
                val targets = kids.firstOrNull { it.id == ID_TARGETS }
                val global = targets == null || elems(old, targets.ps, targets.end).none { it.id in UID_IDS }
                if (!global) { out += raw; continue }
                val keep = kids.filterNot { it.id == ID_SIMPLETAG && isGenreSimpleTag(old, it) }
                val parts = ArrayList<ByteArray>()
                keep.forEach { parts += old.copyOfRange(it.start, it.end) }
                var hasSimple = keep.any { it.id == ID_SIMPLETAG }
                if (simple != null && !placed) { parts += simple; placed = true; hasSimple = true }
                if (!hasSimple) continue // nothing left in this Tag
                out += elem(ID_TAG, parts.fold(ByteArray(0)) { a, b -> a + b })
            }
        }
        if (simple != null && !placed) out += elem(ID_TAG, elem(ID_TARGETS, ByteArray(0)) + simple)
        return if (out.isEmpty()) null else elem(ID_TAGS, out.fold(ByteArray(0)) { a, b -> a + b })
    }

    private fun webm(src: File, tmp: File, genre: String?): Outcome {
        Files.copy(src.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
        RandomAccessFile(tmp, "rw").use { raf ->
            val len = raf.length()
            fun elAt(pos: Long): El {
                raf.seek(pos)
                val buf = ByteArray(minOf(12L, len - pos).toInt()).also { raf.readFully(it) }
                return readEl(buf, 0).let { El(it.id, pos.toInt(), (pos + it.ps).toInt(), it.size) }
            }
            // Locate the Segment.
            var p = 0L
            var seg: El? = null
            while (p < len) {
                val e = elAt(p)
                if (e.id == ID_SEGMENT) { seg = e; break }
                if (e.size < 0) return Outcome.UNSUPPORTED
                p = e.ps + e.size
            }
            if (seg == null) return Outcome.UNSUPPORTED
            val segEnd = if (seg.size < 0) len else seg.ps + seg.size
            if (segEnd != len) return Outcome.UNSUPPORTED
            // Segment size field width = ps - (start + idLen); id is always 4 bytes for Segment.
            val sizeFieldLen = seg.ps - (seg.start + 4)
            val sizePos = (seg.start + 4).toLong()

            var tags: El? = null
            p = seg.ps.toLong()
            while (p < segEnd) {
                val e = elAt(p)
                if (e.size < 0 || e.ps + e.size > segEnd) return Outcome.UNSUPPORTED
                if (e.id == ID_TAGS && tags == null) tags = e
                p = e.ps + e.size
            }
            val oldPayload = tags?.let { t -> ByteArray(t.size.toInt()).also { raf.seek(t.ps.toLong()); raf.readFully(it) } }
            val oldTotal = tags?.let { (it.ps - it.start) + it.size.toInt() } ?: 0
            val fresh = newTags(oldPayload, genre)
            if (tags == null && fresh == null) return Outcome.UNCHANGED

            if (tags != null && fresh != null && (fresh.size == oldTotal || (fresh.size < oldTotal && oldTotal - fresh.size >= 2))) {
                raf.seek(tags.start.toLong()); raf.write(fresh)
                if (fresh.size < oldTotal) raf.write(voidBytes(oldTotal - fresh.size))
            } else {
                if (tags != null) { raf.seek(tags.start.toLong()); raf.write(voidBytes(oldTotal)) }
                if (fresh != null) {
                    raf.seek(len); raf.write(fresh)
                    if (seg.size >= 0) {
                        val newSize = seg.size + fresh.size
                        if (newSize > (1L shl 7 * sizeFieldLen.toInt()) - 2) return Outcome.UNSUPPORTED
                        raf.seek(sizePos); raf.write(sizeVint(newSize, sizeFieldLen.toInt()))
                    }
                }
            }
            raf.fd.sync()
        }
        return Outcome.WRITTEN
    }
}
