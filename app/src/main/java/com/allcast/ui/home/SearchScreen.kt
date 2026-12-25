package com.allcast.ui.home

import com.allcast.ui.components.rise
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.model.Device
import com.allcast.ui.components.ProtocolIconTile
import com.allcast.ui.components.SearchBar
import com.allcast.ui.components.SectionHeader
import com.allcast.ui.components.SegmentedListItem
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import java.text.Normalizer

/**
 * Recherche: one field over the discovered devices (name or protocol), filtered as the user types (locally). A result
 * opens the device's page, as a tap on its home card does: the protocol to cast with is picked there (the recommended
 * one preselected). No protocol shows on the result row.
 */
@Composable
fun SearchScreen(vm: MainViewModel) {
    val query by vm.searchQuery.collectAsStateWithLifecycle()
    val found by vm.devices.collectAsStateWithLifecycle()
    val session by vm.session.collectAsStateWithLifecycle()
    // With the TV being cast, as on the home screen.
    val devices = remember(found, session?.deviceId) { vm.withCastDevice(found, session?.deviceId) }
    val opensEmpty = remember { vm.searchQuery.value.isEmpty() }

    val q = remember(query) { fold(query.trim()) }
    val deviceHits = remember(q, devices) {
        devices.filter { d -> q.isEmpty() || (listOf(d.name) + d.protocols.map { it.label }).any { fold(it).contains(q) } }
    }

    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        SearchBar(
            query = query,
            onQueryChange = { vm.searchQuery.value = it },
            onBack = { vm.back() },
            modifier = Modifier.padding(start = 8.dp, top = 8.dp, end = 12.dp, bottom = 2.dp),
            placeholder = S(R.string.home_search_hint),
            autoFocus = opensEmpty,
            fieldLabel = S(R.string.home_search_hint),
        )
        val insets = WindowInsets.navigationBars.union(WindowInsets.ime).asPaddingValues()
        // A row rises once, the first time it shows: scrolling back to it does not replay its entrance.
        val shown = remember { HashSet<String>() }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 24.dp + insets.calculateBottomPadding()),
        ) {
            if (deviceHits.isNotEmpty()) {
                item(key = "h:devices") { SectionHeader(S(R.string.home_section_devices)) }
                itemsIndexed(deviceHits, key = { _, d -> "d:" + d.id }) { i, d ->
                    val enter = remember { shown.add(d.id) }
                    DeviceResult(
                        vm, d, i, deviceHits.size,
                        Modifier.padding(top = if (i == 0) 8.dp else 4.dp).then(if (enter) Modifier.rise(i, 25) else Modifier),
                    )
                }
            }
            if (q.isNotEmpty() && deviceHits.isEmpty()) {
                item(key = "none") {
                    Text(
                        S(R.string.home_search_none, query.trim()),
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 32.dp),
                        style = Txt.stateBody,
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

/** Lower case without accents, so « ecran » finds « Écran du bureau ». */
private fun fold(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").lowercase()

private val RowPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)

@Composable
private fun DeviceResult(vm: MainViewModel, d: Device, index: Int, count: Int, modifier: Modifier) {
    val protocol = d.primary
    SegmentedListItem(index, count, modifier, inner = 8.dp, padding = RowPadding, onClick = { vm.openDevice(d.id) }) {
        ProtocolIconTile(protocol, deviceGlyph(d, protocol), size = 44.dp, radius = 14.dp, glyphSize = 24.dp)
        // The same line as on its home card (lower case, the cast first); a result row always has a second line.
        val session = vm.session.collectAsStateWithLifecycle().value?.takeIf { vm.isCasting(d.id) }
        ResultTexts(d.name, deviceLine(d, session) ?: S(R.string.home_state_unknown))
    }
}

/** Title RF 16/22 600 over a RF 13/18 line, both on one line, between 14 dp gaps. */
@Composable
private fun androidx.compose.foundation.layout.RowScope.ResultTexts(title: String, subtitle: String) {
    Spacer(Modifier.width(14.dp))
    Column(Modifier.weight(1f)) {
        Text(title, style = Txt.listTitle, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(subtitle, style = Txt.supporting, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Spacer(Modifier.width(14.dp))
}
