package com.tesmaps.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Changes [Tuning] from a computer, only in debug builds. Without extras it only prints the state:
 *
 * `adb shell am broadcast -n com.tesmaps.app/.DebugTuningReceiver --es flow off --es cap on --es hint efficient --ei fps 30 --es quickack off`
 */
class DebugTuningReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TesmapsRuntime.ensureInitialized(context)
        val old = TesmapsRuntime.tuning.value
        val new = old.with(
            flow = intent.getStringExtra("flow"),
            cap = intent.getStringExtra("cap"),
            hint = intent.getStringExtra("hint"),
            fps = if (intent.hasExtra("fps")) intent.getIntExtra("fps", 0) else null,
            quickack = intent.getStringExtra("quickack"),
        )
        if (new != old) TesmapsRuntime.setTuning(context, new)
        setResult(0, new.toString(), null)
    }
}
