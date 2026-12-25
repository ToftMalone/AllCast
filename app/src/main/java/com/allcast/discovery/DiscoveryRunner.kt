package com.allcast.discovery

import com.allcast.model.Device
import com.allcast.protocol.airplay.Plist
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Where incoming datagrams go. Called from the sockets' receive threads. */
interface LanSink {
    /**
     * An mDNS datagram; [from]: the sender's address, null when unknown (the phone's own datagrams never get here: its
     * own mDNS responder is no other device, for the cache as for the network check). Each instance's records stay
     * bound to the sender that announced them ([MdnsCache.ingest]). [announced]: whether an address a record announces
     * may be taken (on the Wi-Fi network's link, not the phone's own).
     */
    fun onMdns(data: ByteArray, length: Int, legacyUnicast: Boolean, from: String? = null, announced: (String) -> Boolean = { true })

    /** A datagram that came to the SSDP search socket from [from], an IPv4 address of the Wi-Fi's link ([Ssdp]). */
    fun onSsdp(data: ByteArray, length: Int, from: String) {}
}

/**
 * The local network as discovery uses it: multicast datagrams out, and HTTP to local addresses. On Android, sockets
 * bound to the Wi-Fi network (LanSockets.kt); in tests, a fake. Every call may block: the runner calls them on its IO
 * scope. [close] closes every socket and ends the receive threads.
 */
interface LanLink {
    /** One mDNS datagram to 224.0.0.251:5353, from the query socket (its replies come back as legacy unicast). */
    fun sendMdns(packet: ByteArray)
    fun httpGet(url: String): String?
    /** One mDNS datagram straight to [ip]:5353 (RFC 6762 §5.5), from the query socket: its replies come back to it. */
    fun sendMdnsTo(ip: String, packet: ByteArray) {}
    /** One SSDP M-SEARCH to 239.255.255.250:1900 from the search socket ([Ssdp]): its replies come back to it. */
    fun sendSsdp(packet: ByteArray) {}
    /** `GET /info` of an AirPlay receiver at [ip]:[port]: the body (a plist), null when nothing answers with a 200. */
    fun airplayInfo(ip: String, port: Int = 7000): ByteArray? = null
    /** A socket could not be bound to the Wi-Fi network: Android keeps Allcast off it (a VPN without local access). */
    val bindRefused: Boolean get() = false
    /** The query socket opened: [sendMdns] really sends (else the network check cannot conclude). */
    val canQuery: Boolean get() = true
    fun close()
}

/**
 * Runs a [DiscoveryEngine] on the local network: it sends the queries on schedule, hands what comes back to the
 * engine, fetches AirPlay's `/info` and Samsung's REST answer, expires what is old, and publishes the
 * devices ranked ([DeviceRanker], mirroring first). It holds no Android object: the Android layer (DeviceDiscovery)
 * opens the [LanLink] and feeds the Wi-Fi Direct peers; the JVM tests run it with fakes.
 *
 * Thread-safety: the engine is only touched under one lock; [start], [stop] and [refresh] may come from any thread.
 */
class DiscoveryRunner(
    private val clock: () -> Long,
    private val locale: () -> Locale = { Locale.getDefault() },
    private val timing: Timing = Timing(),
    /** The technical journal's lines about Miracast TVs on the LAN (DiscoveryEngine.LanTvNote), each once per run. */
    private val journal: (DiscoveryEngine.LanTvNote) -> Unit = {},
) {
    data class Timing(
        /**
         * mDNS queries: the first interval (RFC 6762 §5.2: at least 1 s), doubled each time up to [mdnsMaxIntervalMs].
         * The search never stops while the app is on screen: a TV just turned on shows within about ten seconds.
         */
        val mdnsFirstIntervalMs: Long = 1_000,
        val mdnsMaxIntervalMs: Long = 10_000,
        /** Housekeeping: expiry, follow-ups, fetches, publication. */
        val tickMs: Long = 1_000,
        /** How long the home screen says « Recherche… » after a start or a refresh. */
        val liveWindowMs: Long = 12_000,
        /** HTTP requests at once. */
        val httpParallelism: Int = 4,
        /** The network check's mDNS probes ([Mdns.probeQuery]), after the link opens and after each refresh. */
        val probeAtMs: List<Long> = listOf(0, 4_000, 9_000),
        /**
         * SSDP searches for Miracast TVs ([Ssdp]): at these times after a start or a refresh (twice, as UDP may lose
         * one), then every [ssdpEveryMs].
         */
        val ssdpAtMs: List<Long> = listOf(0, 2_000),
        val ssdpEveryMs: Long = 20_000,
    )

    private val lock = Any()
    private var engine = DiscoveryEngine(clock)

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    /** The devices, ranked for mirroring. */
    val devices: StateFlow<List<Device>> = _devices.asStateFlow()

    private val _live = MutableStateFlow(false)
    /** Within the first seconds after a start or a refresh: the quick search (it goes on after it, at a slower pace). */
    val live: StateFlow<Boolean> = _live.asStateFlow()

    /** The current run: a child of the caller's scope, cancelled by [stop] with everything launched in it. */
    private var scope: CoroutineScope? = null
    private var runJob: Job? = null
    private var link: LanLink? = null
    private var scheduleJobs = ArrayList<Job>()
    private val answered = AtomicBoolean(false)
    private var inFlight = HashSet<String>()
    private var http: Semaphore = Semaphore(timing.httpParallelism)
    /**
     * What the previous run found, still shown after a restart on the same network (the app coming back to the
     * foreground) until the new run finds each device again, or [carryUntil] (by [clock]) passes. In memory only.
     */
    private var carried: List<Device> = emptyList()
    private var carryUntil = 0L

    private val sink = object : LanSink {
        override fun onMdns(data: ByteArray, length: Int, legacyUnicast: Boolean, from: String?, announced: (String) -> Boolean) {
            if (from != null && DnsCodec.isResponse(data, length)) heard(from)
            val events = synchronized(lock) { engine.onMdnsPacket(data, length, legacyUnicast, from, announced) }
            if (events.isNotEmpty()) answered.set(true)
        }

        override fun onSsdp(data: ByteArray, length: Int, from: String) {
            synchronized(lock) { engine.onSsdp(data, length, from) }
        }
    }

    /** The journal lines already written in this run (DiscoveryEngine.LanTvNote), capped. */
    private val noted = HashSet<DiscoveryEngine.LanTvNote>()

    val running: Boolean get() = synchronized(lock) { scope != null }

    // The network check (discovery/NetworkCheck.kt): who answers mDNS on the Wi-Fi. In memory, for this run only.

    private var gatewayIp: String? = null
    /** Addresses other than the gateway's that sent an mDNS response (capped). */
    private val othersHeard = HashSet<String>()
    private var gatewayHeard = false
    private var probesSent = 0
    /** When the current measure began (the link opened, or a refresh), by [clock]; null without a link. */
    private var checkSince: Long? = null

    private val _multicast = MutableStateFlow(MulticastCheck.Unknown)
    /** Whether multicast reaches anyone on the Wi-Fi ([MulticastCheck]). */
    val multicast: StateFlow<MulticastCheck> = _multicast.asStateFlow()

    private val _lanRefused = MutableStateFlow(false)
    /** Android refused to bind discovery's sockets to the Wi-Fi ([LanLink.bindRefused]). */
    val lanRefused: StateFlow<Boolean> = _lanRefused.asStateFlow()

    /** What the network check measured, for the technical journal: no address, only counts. */
    fun multicastDetail(): String = synchronized(lock) {
        val others = othersHeard.size
        buildString {
            append("mdns: ")
            if (others == 0 && !gatewayHeard) append("silent after ").append(probesSent).append(if (probesSent == 1) " probe" else " probes")
            else {
                append(if (others == 0) "no other host" else if (others == 1) "1 other host" else "$others other hosts").append(" answered")
                append(if (gatewayHeard) ", box answered" else ", box silent")
            }
        }
    }

    /** Heard an mDNS response from [from] (any service: it proves multicast from other devices arrives). */
    private fun heard(from: String) = synchronized(lock) {
        if (from == gatewayIp) gatewayHeard = true
        else if (othersHeard.size < MAX_HEARD) othersHeard += from
    }

    /**
     * Starts in [scope] (an IO scope). [openLink] opens the sockets (null when the local network cannot be searched:
     * no Wi-Fi network, or no permission); Wi-Fi Direct peers still come through [onMiracastPeers]. Forgets what an
     * earlier run found (the network may have changed), unless [carry]: then the devices published now stay listed
     * until this run finds them again or its live window ends, so that a page showing one of them does not go blank
     * while the network answers again. Returns at once: the sockets open on [scope].
     */
    fun start(scope: CoroutineScope, gatewayIp: String?, carry: Boolean = false, openLink: ((LanSink) -> LanLink?)?) {
        stop()
        val previous = _devices.value
        val job = SupervisorJob(scope.coroutineContext[Job])
        val run = CoroutineScope(scope.coroutineContext + job)
        synchronized(lock) {
            engine = DiscoveryEngine(clock, gatewayIp)
            this.scope = run
            runJob = job
            http = Semaphore(timing.httpParallelism)
            inFlight = HashSet()
            carried = if (carry) previous else emptyList()
            carryUntil = if (carry) clock() + timing.liveWindowMs else 0L
            this.gatewayIp = gatewayIp
            othersHeard.clear()
            gatewayHeard = false
            probesSent = 0
            checkSince = null
            noted.clear()
        }
        _multicast.value = MulticastCheck.Unknown
        _lanRefused.value = false
        answered.set(false)
        if (!carry) _devices.value = emptyList()
        _live.value = true
        run.launch {
            val l = openLink?.let { runCatching { it(sink) }.getOrNull() }
            synchronized(lock) {
                if (this@DiscoveryRunner.scope !== run) { l?.close(); return@launch }
                link = l
                if (l != null) checkSince = clock()
            }
            _lanRefused.value = l?.bindRefused == true
            restartSchedules()
        }
        run.launch { housekeeping() }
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
        // The network check measures anew, unless someone was already heard (that stays true for the run).
        synchronized(lock) {
            if (othersHeard.isEmpty()) {
                gatewayHeard = false
                probesSent = 0
                if (link != null) checkSince = clock()
            }
        }
        if (_multicast.value != MulticastCheck.Heard) _multicast.value = MulticastCheck.Unknown
        restartSchedules()
    }

    /** A Wi-Fi Direct peer list (DiscoveryEngine.onMiracastPeers), received at [at] (by [clock]). */
    fun onMiracastPeers(peers: List<MiracastPeer>, at: Long = clock()) {
        synchronized(lock) { engine.onMiracastPeers(peers, at) }
        publish()
    }

    /** A CASTV2 receiver status, read when Allcast connects to the receiver (Discovery.onCastStatus). */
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
        started += s.launch { probeSchedule() }
        started += s.launch { ssdpSchedule() }
        started += s.launch {
            delay(timing.liveWindowMs)
            // The network check's verdict lands with the end of the search, not up to a tick later (no tip flashing
            // before the findings replace it).
            _multicast.value = multicastNow()
            _live.value = false
        }
        synchronized(lock) { scheduleJobs.addAll(started) }
    }

    private fun currentLink(): LanLink? = synchronized(lock) { link }

    /** RFC 6762 §5.2: queries at 0, 1, 3, 7, 15, 25… s, the interval doubling up to a cap, with the known answers. */
    private suspend fun mdnsSchedule() {
        var interval = timing.mdnsFirstIntervalMs
        var id = 1
        while (true) {
            val l = currentLink() ?: return
            // Questions with the QU bit, from the ephemeral port: legacy-unicast and QU-honouring responders reply to
            // us; the others multicast, which the 5353 listener hears (discovery.md, corrections 2).
            // One record that cannot be written back must not end the queries for good.
            val packets = runCatching { synchronized(lock) { engine.mdnsQueries(unicastResponse = true, id = id++ and 0xFFFF) } }.getOrDefault(emptyList())
            packets.forEach { runCatching { l.sendMdns(it) } }
            delay(interval)
            interval = (interval * 2).coerceAtMost(timing.mdnsMaxIntervalMs)
        }
    }

    /** SSDP searches at [Timing.ssdpAtMs], then every [Timing.ssdpEveryMs]. */
    private suspend fun ssdpSchedule() {
        var at = 0L
        for (t in timing.ssdpAtMs) {
            delay((t - at).coerceAtLeast(0))
            at = t
            val l = currentLink() ?: return
            engine().ssdpSearches().forEach { runCatching { l.sendSsdp(it) } }
        }
        while (true) {
            delay(timing.ssdpEveryMs)
            val l = currentLink() ?: return
            engine().ssdpSearches().forEach { runCatching { l.sendSsdp(it) } }
        }
    }

    private fun engine(): DiscoveryEngine = synchronized(lock) { engine }

    /** The network check's probes at [Timing.probeAtMs]: a DNS-SD enumeration every responder answers. */
    private suspend fun probeSchedule() {
        var at = 0L
        for ((i, t) in timing.probeAtMs.withIndex()) {
            delay((t - at).coerceAtLeast(0))
            at = t
            val l = currentLink() ?: return
            if (!l.canQuery) return
            if (runCatching { l.sendMdns(Mdns.probeQuery(id = 0xA110 + i)) }.isSuccess) synchronized(lock) { probesSent++ }
        }
    }

    /** The network check's verdict now ([MulticastCheck]). */
    private fun multicastNow(): MulticastCheck = synchronized(lock) {
        val since = checkSince
        val l = link
        when {
            othersHeard.isNotEmpty() -> MulticastCheck.Heard
            l == null || since == null || !l.canQuery -> MulticastCheck.Unknown
            probesSent >= 2 && clock() - since >= timing.liveWindowMs ->
                if (gatewayHeard) MulticastCheck.GatewayOnly else MulticastCheck.Silent
            else -> MulticastCheck.Unknown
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
        _multicast.value = multicastNow()
        currentLink()?.let { if (it.bindRefused) _lanRefused.value = true }
        val events = synchronized(lock) { engine.tick() }
        if (events.isNotEmpty()) answered.set(true)
        val l = currentLink()
        if (l != null) {
            // Refresh questions every tick (the cache asks each record once per refresh point); the questions for what
            // answers left out only after answers came or services changed.
            val missing = answered.getAndSet(false)
            val q = runCatching { synchronized(lock) { engine.mdnsFollowUps(unicastResponse = true, missing = missing) } }.getOrDefault(emptyList())
            q.forEach { runCatching { l.sendMdns(it) } }
            // A name another sender claims: its holder is asked whether it still answers for it (MdnsCache).
            val contested = runCatching { synchronized(lock) { engine.mdnsChallenges() } }.getOrDefault(emptyList())
            for ((ip, packet) in contested) {
                runCatching { l.sendMdnsTo(ip, packet) }
                runCatching { l.sendMdns(packet) }
            }
            val airplay = synchronized(lock) { engine.airplayProbes().map { it to engine.airplayProbeQueries(id = 0) } }
            for ((ip, packets) in airplay) {
                if (!LanAddress.isLocalHost(ip)) continue
                packets.forEach { runCatching { l.sendMdnsTo(ip, it) } }
                fetch("a:$ip") { e ->
                    val body = l.airplayInfo(ip)
                    // Decoded here, not under the runner's lock.
                    val plist = body?.let { Plist.decodeOrNull(it) }
                    apply(e) { if (body != null) it.onAirPlayInfoDecoded(ip, plist) else it.onAirPlayInfoFailed(ip) }
                }
            }
            // A Miracast TV that answered SSDP: its description (a Roku's device-info, an LG or Panasonic UPnP
            // description at the address that answered), for its name. One GET, nothing else is ever sent to it.
            val tvs = synchronized(lock) { engine.tvDescribes() }
            for ((key, url) in tvs) fetch("t:$key") { e ->
                val body = if (LanAddress.isLocalUrl(url)) l.httpGet(url)?.takeIf { it.length <= TvPlatforms.MAX_BODY } else null
                apply(e) { it.onTvDescription(key, body) }
            }
            val samsung = synchronized(lock) { engine.samsungProbes() }
            for (ip in samsung) fetch("s:$ip") { e ->
                val json = if (LanAddress.isLocalHost(ip)) l.httpGet(SamsungRest.url(ip)) else null
                apply(e) { if (json != null) it.onSamsungInfo(ip, json) else it.onSamsungFailed(ip) }
            }
        }
        publish()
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
        val now = clock()
        val (fresh, carry, notes) = synchronized(lock) {
            if (carried.isNotEmpty() && now >= carryUntil) carried = emptyList()
            val devices = engine.devices()
            val new = engine.drainNotes().filter { n -> noted.size < MAX_NOTED && noted.add(n) }
            Triple(devices, carried, new)
        }
        for (n in notes) runCatching { journal(n) }
        val list = if (carry.isEmpty()) fresh else fresh + carry.filter { old -> fresh.none { sameDevice(it, old) } }
        _devices.value = DeviceRanker.rank(list, locale())
    }

    /** A device of the new run is one of the previous run's: same id, a MAC in common, or an address in common. */
    private companion object {
        /** Distinct other hosts kept for the network check: more says nothing more. */
        const val MAX_HEARD = 64
        /** Distinct journal lines about Miracast TVs on the LAN written per run. */
        const val MAX_NOTED = 300
    }

    private fun sameDevice(a: Device, b: Device): Boolean =
        a.id == b.id || a.macs.any { it in b.macs } || a.endpoints.any { e -> e.host.isNotEmpty() && b.endpoints.any { it.host == e.host } }
}
