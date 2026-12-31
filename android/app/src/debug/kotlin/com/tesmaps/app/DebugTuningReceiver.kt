package com.tesmaps.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Changes [Tuning] from a computer, only in debug builds. Without extras it only prints the state:
 *
 * `adb shell am broadcast -n com.tesmaps.app/.DebugTuningReceiver --es flow on --es net on --es hint efficient --ei fps 30`
 *
 * The names are those of [Flag], and `cap`, `hint` and `fps`.
 */
class DebugTuningReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TesmapsRuntime.ensureInitialized(context)
        val old = TesmapsRuntime.tuning.value
        val new = old.with { name ->
            intent.getStringExtra(name) ?: intent.getIntExtra(name, -1).takeIf { it >= 0 }?.toString()
        }
        if (new != old) TesmapsRuntime.setTuning(context, new)
        setResult(0, new.toString(), null)
    }
}
