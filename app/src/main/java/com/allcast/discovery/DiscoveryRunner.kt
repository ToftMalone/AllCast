package com.allcast.discovery

import com.allcast.model.Device
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Where incoming datagrams go. Called from the sockets' receive threads. */
interface LanSink {
    fun onMdns(data: ByteArray, length: Int, legacyUnicast: Boolean)
    fun onSsdp(text: String, sourceIp: String)
}

/**
 * The local network as discovery uses it: multicast datagrams out, and HTTP to local addresses. On Android, sockets
 * bound to the Wi-Fi network (LanSockets.kt); in tests, a fake. Every call may block: the runner calls them on its IO
 * scope. [close] closes every socket and ends the receive threads.
 */
interface LanLink {
    /** One mDNS datagram to 224.0.0.251:5353, from the query socket (its replies come back as legacy unicast). */
    fun sendMdns(packet: ByteArray)
    /** One M-SEARCH to 239.255.255.250:1900, from the search socket. */
    fun sendSsdp(packet: ByteArray)
    fun httpGet(url: String): String?
    fun httpSoap(url: String, soapAction: String, body: String): String?
    /** One mDNS datagram straight to [ip]:5353 (RFC 6762 §5.5), from the query socket: its replies come back to it. */
    fun sendMdnsTo(ip: String, packet: ByteArray) {}
    /** `GET /info` of an AirPlay receiver at [ip]:[port]: the body (a plist), null when nothing answers with a 200. */
    fun airplayInfo(ip: String, port: Int = 7000): ByteArray? = null
    fun close()
}

/**
 * Runs a [DiscoveryEngine] on the local network: it sends the queries on schedule, hands what comes back to the
 * engine, fetches descriptions, transport states and Samsung's REST answer, expires what is old, and publishes the
 * devices ranked ([DeviceRanker], mirroring first). It holds no Android object: the Android layer (DeviceDiscovery)
 * opens the [LanLink] and feeds the Wi-Fi Direct peers; the JVM tests run it with fakes.
 *
 * Thread-safety: the engine is only touched under one lock; [start], [stop] and [refresh] may come from any thread.
 */
class DiscoveryRunner(
    private val clock: () -> Long,
    private val locale: () -> Locale = { Locale.getDefault() },
    private val timing: Timing = Timing(),
) {
    data class Timing(
        /** mDNS queries: the first interval (RFC 6762 §5.2: at least 1 s), doubled each time up to [mdnsMaxIntervalMs]. */
        val mdnsFirstIntervalMs: Long = 1_000,
        val mdnsMaxIntervalMs: Long = 60_000,
        /** M-SEARCH rounds (every search target each time) at start, the delays between them, then a round every [ssdpRepeatMs]. */
        val ssdpBurstDelaysMs: List<Long> = listOf(1_000, 2_000),
        val ssdpRepeatMs: Long = 60_000,
        /** Housekeeping: expiry, follow-ups, fetches, publication. */
        val tickMs: Long = 1_000,
        /** `GetTransportInfo` of each renderer. */
        val transportPollMs: Long = 10_000,
        /** How long the home screen says « Recherche… » after a start or a refresh. */
        val liveWindowMs: Long = 12_000,
        /** HTTP requests at once. */
        val httpParallelism: Int = 4,
    )

    private val lock = Any()
    private var engine = DiscoveryEngine(clock)

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    /** The devices, ranked for mirroring. */
    val devices: StateFlow<List<Device>> = _devices.asStateFlow()

    private val _live = MutableStateFlow(false)
    /** Within the first seconds after a start or a refresh: still searching. */
    val live: StateFlow<Boolean> = _live.asStateFlow()

    /** The current run: a child of the caller's scope, cancelled by [stop] with everything launched in it. */
    private var scope: CoroutineScope? = null
    private var runJob: Job? = null
    private var link: LanLink? = null
    private var scheduleJobs = ArrayList<Job>()
    private val answered = AtomicBoolean(false)
    private var inFlight = HashSet<String>()
    private var http: Semaphore = Semaphore(timing.httpParallelism)

    private val sink = object : LanSink {
        override fun onMdns(data: ByteArray, length: Int, legacyUnicast: Boolean) {
            val events = synchronized(lock) { engine.onMdnsPacket(data, length, legacyUnicast) }
            if (events.isNotEmpty()) answered.set(true)
        }

        override fun onSsdp(text: String, sourceIp: String) {
            synchronized(lock) { engine.onSsdpPacket(text, sourceIp) }
        }
    }

    /** The sink [LanLink]s deliver to. */
    val lanSink: LanSink get() = sink

    val running: Boolean get() = synchronized(lock) { scope != null }

    /**
     * Starts in [scope] (an IO scope). [openLink] opens the sockets (null when the local network cannot be searched:
     * no Wi-Fi network, or no permission); Wi-Fi Direct peers still come through [onMiracastPeers]. Forgets what an
     * earlier run found (the network may have changed).
     */
    fun start(scope: CoroutineScope, gatewayIp: String?, openLink: ((LanSink) -> LanLink?)?) {
        stop()
        val job = SupervisorJob(scope.coroutineContext[Job])
        val run = CoroutineScope(scope.coroutineContext + job)
        synchronized(lock) {
            engine = DiscoveryEngine(clock, gatewayIp)
            this.scope = run
            runJob = job
            http = Semaphore(timing.httpParallelism)
            inFlight = HashSet()
        }
        answered.set(false)
        _devices.value = emptyList()
        _live.value = true
        run.launch {
            val l = openLink?.let { runCatching { it(sink) }.getOrNull() }
            synchronized(lock) {
                if (this@DiscoveryRunner.scope !== run) { l?.close(); return@launch }
                link = l
            }
            restartSchedules()
        }
        run.launch { housekeeping() }
        run.launch {
            while (isActive) {
                delay(timing.transportPollMs)
                pollTransport()
            }
        }
    }

    /**
     * Stops every job, fetches in flight included, and closes the sockets. What was found stays published until the
     * next [start].
     */
    fun stop() {
        val (l, job) = synchronized(lock) {
            val l = link
            val job = runJob
            link = null
            scope = null
            runJob = null
            scheduleJobs = ArrayList()
            l to job
        }
        job?.cancel()
        runCatching { l?.close() }
        _live.value = false
    }

    /** « Relancer la recherche »: queries start again from their first interval, and the search shows as live. */
    fun refresh() {
        if (!running) return
        restartSchedules()
    }

    /** The peers of a Wi-Fi Direct scan (the list replaces the previous one), received at [at] (by [clock]). */
    fun onMiracastPeers(peers: List<MiracastPeer>, at: Long = clock()) {
        synchronized(lock) { engine.onMiracastPeers(peers, at) }
        publish()
    }

    /** A CASTV2 receiver status (when a later step reads them). */
    fun onCastStatus(castId: String, status: CastReceiverStatus) {
        synchronized(lock) { engine.onCastStatus(castId, status) }
        publish()
    }

    private fun restartSchedules() {
        val s = synchronized(lock) { scope } ?: return
        val old = synchronized(lock) { scheduleJobs.also { scheduleJobs = ArrayList() } }
        old.forEach { it.cancel() }
        _live.value = true
        val started = ArrayList<Job>()
        started += s.launch { mdnsSchedule() }
        started += s.launch { ssdpSchedule() }
        started += s.launch {
            delay(timing.liveWindowMs)
            _live.value = false
        }
        synchronized(lock) { scheduleJobs.addAll(started) }
    }

    private fun currentLink(): LanLink? = synchronized(lock) { link }

    /** RFC 6762 §5.2: queries at 0, 1, 3, 7, 15… s, the interval doubling up to a cap, with the known answers. */
    private suspend fun mdnsSchedule() {
        var interval = timing.mdnsFirstIntervalMs
        var id = 1
        while (true) {
            val l = currentLink() ?: return
            // Questions with the QU bit, from the ephemeral port: legacy-unicast and QU-honouring responders reply to
            // us; the others multicast, which the 5353 listener hears (discovery.md, corrections 2).
            val packets = synchronized(lock) { engine.mdnsQueries(unicastResponse = true, id = id++ and 0xFFFF) }
            packets.forEach { runCatching { l.sendMdns(it) } }
            delay(interval)
            interval = (interval * 2).coerceAtMost(timing.mdnsMaxIntervalMs)
        }
    }

    private suspend fun ssdpSchedule() {
        fun round() {
            val l = currentLink() ?: return
            for (st in Ssdp.SearchTargets) runCatching { l.sendSsdp(Ssdp.mSearch(st).toByteArray(Charsets.UTF_8)) }
        }
        round()
        for (d in timing.ssdpBurstDelaysMs) {
            delay(d)
            round()
        }
        while (true) {
            delay(timing.ssdpRepeatMs)
            round()
        }
    }

    private suspend fun housekeeping() {
        while (true) {
            tickOnce()
            delay(timing.tickMs)
        }
    }

    /** One housekeeping pass (the tests call it directly). */
    internal fun tickOnce() {
        val events = synchronized(lock) { engine.tick() }
        if (events.isNotEmpty()) answered.set(true)
        val l = currentLink()
        if (l != null) {
            // Refresh questions every tick (the cache asks each record once per refresh point); the questions for what
            // answers left out only after answers came or services changed.
            val missing = answered.getAndSet(false)
            val q = synchronized(lock) { engine.mdnsFollowUps(unicastResponse = true, missing = missing) }
            q.forEach { runCatching { l.sendMdns(it) } }
            val urls = synchronized(lock) { engine.descriptionsToFetch() }
            for (url in urls) fetch("d:$url") { e ->
                val xml = l.httpGet(url)
                apply(e) { if (xml != null) it.onUpnpDescription(url, xml) else it.onUpnpDescriptionFailed(url) }
            }
            val airplay = synchronized(lock) { engine.airplayProbes().map { it to engine.airplayProbeQueries(id = 0) } }
            for ((ip, packets) in airplay) {
                if (!LanAddress.isLocalHost(ip)) continue
                packets.forEach { runCatching { l.sendMdnsTo(ip, it) } }
                fetch("a:$ip") { e ->
                    val body = l.airplayInfo(ip)
                    apply(e) { if (body != null) it.onAirPlayInfo(ip, body) else it.onAirPlayInfoFailed(ip) }
                }
            }
            val samsung = synchronized(lock) { engine.samsungProbes() }
            for (ip in samsung) fetch("s:$ip") { e ->
                val json = if (LanAddress.isLocalHost(ip)) l.httpGet(SamsungRest.url(ip)) else null
                apply(e) { if (json != null) it.onSamsungInfo(ip, json) else it.onSamsungFailed(ip) }
            }
        }
        publish()
    }

    /** `GetTransportInfo` of every renderer known (a pass; the tests call it directly). */
    internal fun pollTransport() {
        val l = currentLink() ?: return
        val targets = synchronized(lock) { engine.transportInfoTargets() }
        for (t in targets) fetch("t:${t.udn}") { e ->
            val (action, body) = Upnp.getTransportInfo(t.serviceType)
            val xml = l.httpSoap(t.controlUrl, action, body) ?: return@fetch
            apply(e) { it.onTransportInfo(t.udn, xml) }
        }
    }

    /** Hands a fetched answer to [e] if it is still the current engine (an answer from an earlier run is dropped). */
    private inline fun apply(e: DiscoveryEngine, block: (DiscoveryEngine) -> Unit) {
        synchronized(lock) { if (engine === e) block(e) }
    }

    /**
     * Runs [block] once at a time per [key], at most [Timing.httpParallelism] at once, in the current run (cancelled by
     * [stop]), then publishes. [block] gets the engine of the run that started it.
     */
    private fun fetch(key: String, block: (DiscoveryEngine) -> Unit) {
        val (s, e, f, sem) = synchronized(lock) {
            val s = scope ?: return
            if (!inFlight.add(key)) return
            Fetch(s, engine, inFlight, http)
        }
        s.launch {
            try {
                sem.withPermit { block(e) }
            } finally {
                synchronized(lock) { f.remove(key) }
            }
            publish()
        }
    }

    private data class Fetch(val scope: CoroutineScope, val engine: DiscoveryEngine, val inFlight: HashSet<String>, val http: Semaphore)

    private fun publish() {
        val list = synchronized(lock) { engine.devices() }
        _devices.value = DeviceRanker.rank(list, DeviceRanker.Action.Mirror, locale())
    }
}
