package com.allcast.cast

/**
 * The protocols Allcast casts with: the one place where an implementation is plugged in (docs/cast-core.md §2).
 *
 * Each protocol replaces its own `null` with its CastProtocol, on its own line, and touches nothing else here. A slot
 * left null keeps the app's honest « arrive dans une prochaine version » messages for what that protocol would do.
 */
object Protocols {
    fun registry(): CastRegistry = CastRegistry(
        listOfNotNull<CastProtocol>(
            // Google Cast (com.allcast.protocol.googlecast)
            com.allcast.protocol.googlecast.GoogleCastProtocol(),
            // DLNA / UPnP AV (com.allcast.protocol.dlna)
            com.allcast.protocol.dlna.DlnaProtocol(),
            // AirPlay (com.allcast.protocol.airplay)
            com.allcast.protocol.airplay.AirPlayProtocol(),
            // Browser mode (com.allcast.protocol.browser)
            com.allcast.protocol.browser.BrowserProtocol(),
        ),
    )
}
