package com.humga.avtoolbox

import java.io.File
import java.io.RandomAccessFile

internal data class MovieCover(val imageType: Int, val bytes: ByteArray)

// FFmpeg writes either mdta tags or iTunes cover art per metadata handler.
// Add a second, artwork-only handler to the trailing movie box when both are needed.
internal fun writeMovieCovers(output: File, covers: List<MovieCover>) {
    val coverBoxSize = covers.sumOf { 16L + it.bytes.size } + 8
    val listSize = coverBoxSize + 8
    val metaSize = 12 + 33 + listSize
    val userDataSize = 8 + metaSize
    RandomAccessFile(output, "rw").use { file ->
        val end = file.length()
        var offset = 0L
        while (offset <= end - 8) {
            file.seek(offset)
            val size32 = file.readInt().toLong() and 0xffff_ffffL
            val name = ByteArray(4)
            file.readFully(name)
            val size = when (size32) {
                0L -> end - offset
                1L -> if (end - offset >= 16) file.readLong() else break
                else -> size32
            }
            val headerSize = if (size32 == 1L) 16 else 8
            if (size < headerSize || size > end - offset) break
            if (name.decodeToString() == "moov") {
                if (size != end - offset || size + userDataSize > 0xffff_ffffL && headerSize == 8) break
                if (headerSize == 16) {
                    file.seek(offset + 8)
                    file.writeLong(size + userDataSize)
                } else {
                    file.seek(offset)
                    file.writeInt((size + userDataSize).toInt())
                }
                file.seek(end)
                file.box(userDataSize, "udta")
                file.box(metaSize, "meta")
                file.writeInt(0)
                file.box(33, "hdlr")
                file.writeLong(0)
                file.writeBytes("mdirappl")
                file.write(ByteArray(9))
                file.box(listSize, "ilst")
                file.box(coverBoxSize, "covr")
                for (cover in covers) {
                    file.box(16L + cover.bytes.size, "data")
                    file.writeInt(cover.imageType)
                    file.writeInt(0)
                    file.write(cover.bytes)
                }
                return
            }
            offset += size
        }
    }
    throw MetadataError("The movie could not preserve its cover artwork and text tags together.")
}

private fun RandomAccessFile.box(size: Long, name: String) {
    if (size > 0xffff_ffffL) throw MetadataError("The movie artwork is too large.")
    writeInt(size.toInt())
    writeBytes(name)
}
