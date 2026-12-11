package com.allcast.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.ui.components.AllcastFilterChip
import com.allcast.ui.media.MediaThumb
import com.allcast.ui.components.ProtocolIconTile
import com.allcast.ui.components.SearchBar
import com.allcast.ui.components.SectionHeader
import com.allcast.ui.components.SegmentedListItem
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Tag
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import java.text.Normalizer

/** The filter chips of Recherche. */
private enum class SearchFilter(val label: Int) {
    All(R.string.home_filter_all),
    Devices(R.string.home_filter_devices),
    Media(R.string.home_filter_media),
}

/**
 * Recherche: one field over the discovered devices and the phone's media, filtered as the user types (locally),
 * narrowed by the chips Tout / Appareils / Médias. A device opens its page.
 */
@Composable
fun SearchScreen(vm: MainViewModel) {
    val query by vm.searchQuery.collectAsStateWithLifecycle()
    val devices by vm.devices.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf(SearchFilter.All) }
    val opensEmpty = remember { vm.searchQuery.value.isEmpty() }

    val q = remember(query) { fold(query.trim()) }
    val deviceHits = remember(q, filter, devices) {
        if (filter == SearchFilter.Media) emptyList()
        else devices.filter { d -> q.isEmpty() || (listOf(d.name) + d.protocols.map { it.label }).any { fold(it).contains(q) } }
    }
    val media by vm.media.collectAsStateWithLifecycle()
    // The gallery is read here too, not only by the Médias tab (which asks for the access): Recherche may open first.
    LifecycleResumeEffect(Unit) {
        vm.refreshMedia()
        onPauseOrDispose { }
    }
    val mediaHits = remember(q, filter, media) {
        // Media only once something is typed: the whole library is no search result.
        if (filter == SearchFilter.Devices || q.isEmpty()) emptyList()
        else media.filter { fold(it.title).contains(q) || fold(it.subtitle).contains(q) }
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
            clearLabel = S(R.string.home_search_clear),
            fieldLabel = S(R.string.home_search_hint),
        )
        // Chips are 32 high in a 44 dp touch row.
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SearchFilter.entries.forEach { f ->
                AllcastFilterChip(S(f.label), selected = filter == f, onClick = { filter = f })
            }
        }
        val insets = WindowInsets.navigationBars.union(WindowInsets.ime).asPaddingValues()
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 24.dp + insets.calculateBottomPadding()),
        ) {
            if (deviceHits.isNotEmpty()) {
                item(key = "h:devices") { SectionHeader(S(R.string.home_section_devices)) }
                itemsIndexed(deviceHits, key = { _, d -> "d:" + d.id }) { i, d ->
                    DeviceResult(vm, d, i, deviceHits.size, Modifier.padding(top = if (i == 0) 8.dp else 4.dp))
                }
            }
            if (mediaHits.isNotEmpty()) {
                item(key = "h:media") {
                    SectionHeader(S(R.string.home_section_media), Modifier.padding(top = if (deviceHits.isNotEmpty()) 16.dp else 0.dp))
                }
                itemsIndexed(mediaHits, key = { _, m -> "m:" + m.id }) { i, m ->
                    MediaResult(m, i, mediaHits.size, Modifier.padding(top = if (i == 0) 8.dp else 4.dp))
                }
            }
            if (q.isNotEmpty() && deviceHits.isEmpty() && mediaHits.isEmpty()) {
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

/** Lower case without accents, so « deco » finds « Déco du salon ». */
private fun fold(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").lowercase()

private val RowPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)

@Composable
private fun DeviceResult(vm: MainViewModel, d: Device, index: Int, count: Int, modifier: Modifier) {
    val protocol = d.primary
    SegmentedListItem(index, count, modifier, inner = 8.dp, padding = RowPadding, onClick = { vm.openDevice(d.id) }) {
        ProtocolIconTile(protocol, deviceGlyph(d, protocol), size = 44.dp, radius = 14.dp, glyphSize = 24.dp)
        ResultTexts(d.name, deviceStateLine(d))
        Tag(protocol.label, protocol)
    }
}

@Composable
private fun MediaResult(m: MediaItem, index: Int, count: Int, modifier: Modifier) {
    SegmentedListItem(index, count, modifier, inner = 8.dp, padding = RowPadding) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp))) { MediaThumb(m, glyphSize = 22.dp) }
        ResultTexts(m.title, m.subtitle)
        Tag(
            S(
                when (m.type) {
                    MediaType.Photo -> R.string.home_tag_photos
                    MediaType.Video -> R.string.home_tag_video
                    MediaType.Audio -> R.string.home_tag_music
                },
            ),
        )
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
