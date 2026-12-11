package com.allcast.ui.session

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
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
 * The mockup's mountain lake (viewBox 100 × 100, `xMidYMid slice`): the demo stand-in for the phone's live picture
 * until screen capture lands. Fixed illustration colours, the same in both themes.
 */
@Composable
fun DemoScreenPicture(modifier: Modifier = Modifier) {
    val label = S(R.string.session_preview_a11y)
    Canvas(modifier.fillMaxSize().semantics { contentDescription = label; role = Role.Image }) {
        val s = maxOf(size.width, size.height) / 100f
        translate((size.width - 100f * s) / 2f, (size.height - 100f * s) / 2f) {
            scale(s, s, pivot = androidx.compose.ui.geometry.Offset.Zero) {
                drawRect(Color(0xFFCFE3F5), size = androidx.compose.ui.geometry.Size(100f, 100f))
                drawPath(Lake.backRange, Color(0xFF8EA7C9))
                drawPath(Lake.snowLeft, Color.White)
                drawPath(Lake.snowRight, Color.White)
                drawPath(Lake.frontRange, Color(0xFF5B6F9A))
                drawRect(Color(0xFF7FB0D9), topLeft = androidx.compose.ui.geometry.Offset(0f, 76f), size = androidx.compose.ui.geometry.Size(100f, 24f))
                drawPath(Lake.ripples, Color(0xFFB5D4EE), style = Stroke(2f, cap = StrokeCap.Round))
            }
        }
    }
}

private object Lake {
    private fun path(d: String): Path = PathParser().parsePathString(d).toPath()
    val backRange = path("M-5 70L30 26 52 54 66 36 105 70z")
    val snowLeft = path("M30 26l-8 10 5-2 3 4 4-5 4 3z")
    val snowRight = path("M66 36l-6 8 4-1 2 3 3-4 4 2z")
    val frontRange = path("M-5 78L22 50l20 22 18-14 45 20z")
    val ripples = path("M8 84h22M50 90h30")
}
