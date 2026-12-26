package com.allcast

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.unit.toSize
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sign
import org.robolectric.shadows.ShadowLooper

/**
 * Scrolls this node into sight, up or down, in place of Compose's `performScrollTo`: that one starts a scroll again and
 * again until the node shows, without a limit nor a turn of the clock, so it never ends (a test stuck for good) when the
 * clock is the test's own ([ComposeTestRule.mainClock]'s autoAdvance off) or when there is no more way to go. Here the
 * clock goes on between two tries, and the node that no longer moves is as near as it gets.
 */
fun SemanticsNodeInteraction.scrollIntoSight(compose: ComposeTestRule): SemanticsNodeInteraction {
    var before: Offset? = null
    repeat(20) {
        val node = fetchSemanticsNode("Nothing to scroll to.")
        if (node.positionInRoot == before) return this
        before = node.positionInRoot
        val list = generateSequence(node.parent, SemanticsNode::parent).firstOrNull { SemanticsActions.ScrollBy in it.config }
            ?: throw AssertionError("It is in nothing that scrolls.")
        val axis = list.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) ?: return this
        val coordinates = list.layoutInfo.coordinates
        val view = coordinates.boundsInParent().translate(coordinates.parentLayoutCoordinates?.positionInRoot() ?: Offset.Zero)
        val target = Rect(node.positionInRoot, node.size.toSize())
        val top = target.top - view.top
        val bottom = target.bottom - view.bottom
        val dy = if (sign(top) != sign(bottom)) 0f else if (abs(top) < abs(bottom)) top else bottom
        if (dy == 0f) return this
        compose.runOnUiThread { list.config[SemanticsActions.ScrollBy].action?.invoke(0f, if (axis.reverseScrolling) -dy else dy) }
        repeat(6) {
            compose.mainClock.advanceTimeBy(100)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        }
    }
    return this
}
