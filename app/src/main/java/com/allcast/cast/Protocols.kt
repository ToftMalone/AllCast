package com.allcast.cast

/**
 * The protocols Allcast casts with: the one place where an implementation is plugged in (docs/cast-core.md §2).
 *
 * Each protocol replaces its own `null` with its CastProtocol, on its own line, and touches nothing else here. A slot
 * left null makes the app say honestly that no protocol of the device can do it (« Aucun protocole de cet appareil ne
 * peut recevoir l’écran »), never pretend.
 */
object Protocols {
    fun registry(): CastRegistry = CastRegistry(
        listOfNotNull<CastProtocol>(
            // Google Cast (com.allcast.protocol.googlecast)
            com.allcast.protocol.googlecast.GoogleCastProtocol(),
            // AirPlay (com.allcast.protocol.airplay)
            com.allcast.protocol.airplay.AirPlayProtocol(),
        ),
    )
}
