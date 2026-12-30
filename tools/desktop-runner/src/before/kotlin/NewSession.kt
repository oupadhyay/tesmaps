// For sources from before flow control, so that the rig can measure an old commit with the same runner.
package com.tesmaps.desktop

import com.tesmaps.aap.AapSession
import com.tesmaps.aap.AapVideoConfig
import com.tesmaps.aap.HeadUnitIdentity

internal fun newSession(identity: HeadUnitIdentity, config: AapVideoConfig, listener: AapSession.Listener, port: Int, flow: Boolean) =
    AapSession(identity, config, listener, port = port).also { if (flow) println("this source has no flow control") }
