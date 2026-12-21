# Lessons Learned

```csv
Date,"Context","Mistake/Finding","Lesson/Action Item"
2026-12-05,"Web client hosting on GitHub Pages","Initially targeted ojasw.dev/tesmaps/ inside personal website repo; user preferred zero coupling to website repo","Deploy web/dist directly from oupadhyay/tesmaps via .github/workflows/pages.yml to https://oupadhyay.github.io/tesmaps/"
2026-12-15,"Android 17 VpnService.prepare() silent RESULT_CANCELED","Decompiled Android 17 /system/priv-app/VpnDialogs/VpnDialogs.apk (ConfirmDialog.onCreate) and verified stock APK works on clean Android 17 SDK 37 16KB emulator; ConfirmDialog only silently finishes on DISALLOW_CONFIG_VPN (no_config_vpn) or another non-null Always-on VPN package","Classify DISALLOW_CONFIG_VPN vs Always-on VPN in-app, expose Open VPN Settings + Direct Hotspot (No VPN) fallback mode, and never hardcode 'VPN permission denied by user' for all RESULT_CANCELED responses"
2026-12-15,"Cross-machine debug APK signing","v0.0.1-phase0 APK was signed with Windows debug.keystore while v0.0.2-phase0 APK was built on macOS debug.keystore","Uninstall previous debug APK before installing a debug APK built on a different host, or use a consistent keystore on the active build host"
```
