package com.allcast.ui.session

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cssLineBox
import com.allcast.util.S

/** Background of the live preview, the same in both themes (the TV's black, slightly warm). */
private val PreviewBlack = Color(0xFF0E0B0C)

/**
 * « Ce que voit la TV »: a 16:9 r16 box in near-black with the phone's picture in a centred 9:19.5 r6 frame, inset 8 dp
 * top and bottom. [content] fills that frame.
 */
@Composable
fun LivePreview(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(16.dp))
            .background(PreviewBlack),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .padding(vertical = 8.dp)
                .aspectRatio(9f / 19.5f, matchHeightConstraintsFirst = true)
                .clip(RoundedCornerShape(6.dp)),
            content = content,
        )
    }
}

/** What the TV shows when the mirrored app blocks capture: pure black, `hide_image` and a caption. */
@Composable
fun ProtectedPreview(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // The glyph's line is taller than the icon: keep the mockup's 36 dp box so the caption sits 8 dp below it.
            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                Symbol(Sym.HideImage, Modifier.wrapContentSize(unbounded = true), size = 36.dp, tint = Color.White.copy(alpha = 0.55f), description = null)
            }
            Text(S(R.string.session_protected_preview), style = Txt.labelSmall.cssLineBox(), color = Color.White.copy(alpha = 0.75f))
        }
    }
}

/**
 * The latest picture sent to the TV ([picture], MainViewModel.sessionPreview), cropped to fill the phone frame; before
 * the protocol sends one, the frame stays dark with the `screen_share` glyph.
 */
@Composable
fun ScreenPicture(picture: Bitmap?, modifier: Modifier = Modifier) {
    val label = S(R.string.session_preview_a11y)
    val m = modifier.fillMaxSize().semantics { contentDescription = label; role = Role.Image }
    if (picture != null) {
        Image(picture.asImageBitmap(), contentDescription = null, m, contentScale = ContentScale.Crop)
    } else {
        Box(m, contentAlignment = Alignment.Center) {
            Symbol(Sym.ScreenShare, size = 24.dp, tint = Color.White.copy(alpha = 0.55f), description = null)
        }
    }
}

/**
 * What the TV shows while the cast is paused or a private app is hidden: the card (capture/TvCardArt.kt) as the capture
 * drew it, in the same 16:9 frame as [ProtectedPreview]; before the capture published it, the card's glyph alone.
 * [title]: the card's title, for TalkBack.
 */
@Composable
fun TvCardPreview(picture: Bitmap?, title: String, glyph: String, modifier: Modifier = Modifier) =
    TvFrame(picture, S(R.string.session_preview_card_a11y, title), glyph, modifier)

/** The photo or video on the TV, whole in its 16:9 frame as the capture sends it. */
@Composable
fun MediaPreview(picture: Bitmap?, modifier: Modifier = Modifier) =
    TvFrame(picture, S(R.string.session_preview_a11y), Sym.PhotoLibrary, modifier)

/** The TV's whole frame, 16:9 r16 on near-black; [glyph] until its [picture] comes. */
@Composable
private fun TvFrame(picture: Bitmap?, label: String, glyph: String, modifier: Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(16.dp))
            .background(PreviewBlack)
            .semantics { contentDescription = label; role = Role.Image },
        contentAlignment = Alignment.Center,
    ) {
        if (picture != null) {
            Image(picture.asImageBitmap(), contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } else {
            Symbol(glyph, size = 36.dp, tint = Color.White.copy(alpha = 0.55f), description = null)
        }
    }
}
