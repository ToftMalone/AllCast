package com.allcast.ui.device

import androidx.annotation.StringRes
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.cast.BusyQuestion
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S

/**
 * « Remplacer ce qui passe ? »: the TV already plays something for somebody (cast/TvInUse.kt). Nothing that would
 * interrupt it was sent; « Annuler », Back or a tap outside leave it as it is, and the cast does not start.
 */
@Composable
fun BusyDialog(vm: MainViewModel) {
    val q = vm.busyQuestion.collectAsStateWithLifecycle().value ?: return
    AlertDialog(
        onDismissRequest = { vm.answerBusy(false) },
        icon = { Symbol(Sym.Tv, size = 28.dp, tint = cs.primary, description = null) },
        title = { Text(S(R.string.busy_title)) },
        text = { Text(if (q.test) busyText(q, R.string.busy_body_app_test, R.string.busy_body_test) else busyText(q, R.string.busy_body_app, R.string.busy_body), style = Txt.body, color = cs.onSurfaceVariant) },
        confirmButton = { TextButton({ vm.answerBusy(true) }) { Text(S(R.string.busy_replace)) } },
        dismissButton = { TextButton({ vm.answerBusy(false) }) { Text(S(R.string.busy_cancel)) } },
    )
}

/** What runs on which TV: [named] when the TV gives the app's name, else [unnamed]. */
internal fun busyText(q: BusyQuestion, @StringRes named: Int, @StringRes unnamed: Int): String {
    val tv = nameInSentence(shortName(q.deviceName))
    return if (q.app != null) S(named, q.app, tv) else S(unnamed, tv)
}
