package com.tesmaps.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Changes [Tuning] from a computer, only in debug builds. Without extras it only prints the state:
 *
 * `adb shell am broadcast -n com.tesmaps.app/.DebugTuningReceiver --es flow on --es bbr on --es hint efficient --ei fps 30`
 *
 * The names are all 16 [Flag] IDs (including `cap`, `native_fit`, and `outage`), plus `hint` and `fps`.
 */
class DebugTuningReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TesmapsRuntime.ensureInitialized(context)
        val old = TesmapsRuntime.tuning.value
        val new = applyExtras(old, intent::getStringExtra, intent::getIntExtra)
        if (new != old) TesmapsRuntime.setTuning(context, new)
        setResult(0, new.toString(), null)
    }

    internal companion object {
        fun applyExtras(
            current: Tuning,
            getString: (String) -> String?,
            getInt: (String, Int) -> Int,
        ): Tuning = current.with { name ->
            getString(name) ?: getInt(name, -1).takeIf { it >= 0 }?.toString()
        }
    }
}
