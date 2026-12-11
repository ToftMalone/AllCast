package com.allcast.stream

import android.content.ContentResolver
import android.net.Uri
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * A MediaStore item (content:// URI) as a [SeekableSource]: each request opens its own file descriptor and seeks with
 * the channel, so ranges cost nothing. [size] comes from the descriptor (statSize), -1 when the provider cannot say
 * (then the file is served whole).
 */
class ContentUriSource(private val resolver: ContentResolver, private val uri: Uri) : SeekableSource {
    override val size: Long by lazy {
        runCatching { resolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: -1L
    }

    override fun open(offset: Long): InputStream {
        val pfd = resolver.openFileDescriptor(uri, "r") ?: throw IOException("cannot open $uri")
        val input = FileInputStream(pfd.fileDescriptor)
        if (offset > 0) {
            try {
                input.channel.position(offset)
            } catch (e: Exception) {
                // Not seekable (a pipe): read through.
                input.skipNBytesCompat(offset)
            }
        }
        return object : FilterInputStream(input) {
            override fun close() {
                runCatching { super.close() }
                runCatching { pfd.close() }
            }
        }
    }
}
