package com.allcast.share

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.allcast.AllcastApplication
import com.allcast.MainActivity

/**
 * « Partager » to Allcast, from any app. The share sheet may start it in the sharing app's task: it shows nothing, takes
 * the share ([ShareDesk]), brings Allcast's one screen to the front in Allcast's own task, and is gone. MainActivity's
 * intent carries nothing but the right to read the files: rotated, recreated, or opened again from the recent apps, it
 * has no share to play again.
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val again = savedInstanceState != null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (!again) take()
        finish()
    }

    private fun take() {
        val app = application as? AllcastApplication ?: return
        val share = ShareIntake.read(intent, packageName)
        // Before this activity ends, and with it the right to read that came with its intent.
        app.share.receive(share.uris.map(Uri::toString), share.refused, share.tooMany)
        fun main() = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(this, MainActivity::class.java)
            // The MainActivity there is, whatever dialog is over it: never a second one.
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { startActivity(main().alsoReading(app, share.uris)) }.recoverCatching { startActivity(main()) }
    }
}
