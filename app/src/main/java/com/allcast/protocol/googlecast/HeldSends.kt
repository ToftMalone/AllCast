package com.allcast.protocol.googlecast

/**
 * Packets put while a thread holds [MirrorSession]'s lock, sent once it let go of it ([holding]). A UDP send can wait
 * (a key frame bigger than the room left in the socket's send buffer, a busy Wi-Fi): under the lock, that wait would
 * hold up the receiver's acknowledgements, NACKs and picture-loss requests (the RTCP thread) and the retransmissions
 * and kickstarts (the clock thread). Each thread keeps its own packets, in the order they were put.
 */
internal object HeldSends {
    @PublishedApi internal val held = ThreadLocal<ArrayList<Pair<(ByteArray) -> Unit, ByteArray>>?>()

    /** [send], deferred while the calling thread is inside [holding]. */
    fun wrap(send: (ByteArray) -> Unit): (ByteArray) -> Unit = { packet ->
        val h = held.get()
        if (h != null) h += send to packet else send(packet)
    }

    /** Runs [block], then sends what it put (also when it returns early or throws). Nested calls send at the outer end. */
    inline fun <T> holding(block: () -> T): T {
        if (held.get() != null) return block()
        val list = ArrayList<Pair<(ByteArray) -> Unit, ByteArray>>()
        held.set(list)
        try {
            return block()
        } finally {
            held.set(null)
            flush(list)
        }
    }

    @PublishedApi internal fun flush(list: List<Pair<(ByteArray) -> Unit, ByteArray>>) {
        for ((send, packet) in list) send(packet)
    }
}
