package com.tesmaps.desktop

import com.tesmaps.aap.AapSession
import com.tesmaps.aap.AapVideoConfig
import com.tesmaps.aap.HeadUnitIdentity

internal fun newSession(identity: HeadUnitIdentity, config: AapVideoConfig, listener: AapSession.Listener, port: Int, flow: Boolean) =
    AapSession(identity, config, listener, port = port, flowControl = flow)
