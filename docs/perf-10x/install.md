# Getting a new build onto the phone

The installed app has the PC's debug key (`4b4a3c7e...`). This Mac has another one (`87dbf54c...`). Android accepts an
update only with the same key. **Uninstalling is not a way out: it deletes the pairing code and both certificates.**

## Recommendation: A, build here and sign on the PC

One round trip through Tailscale, then the app is updated like always: same data, same permissions, same VPN consent,
and the way back is one command. Use B only if the PC is not reachable.

## A. Build here, sign on the PC

**1. This Mac**

```bash
bash tools/perf/build-apk.sh <worktree>                 # prints file and sha256
tailscale file cp .perf/apk/tesmaps-<version>-<commit>.apk orange-desktop:
```

**2. The PC, in PowerShell.** The file arrives in Downloads. Fill in the name and the sha256 from step 1.

```powershell
$in   = "$HOME\Downloads\tesmaps-<version>-<commit>.apk"
$want = '<sha256>'
if ((Get-FileHash $in -Algorithm SHA256).Hash.ToLower() -ne $want) { throw 'This is not the file that the Mac sent' }
$out  = $in -replace '\.apk$', '-pc.apk'
$tool = (Get-ChildItem "$env:LOCALAPPDATA\Android\Sdk\build-tools" | Sort-Object { [version]($_.Name -replace '-.*') } | Select-Object -Last 1).FullName + '\apksigner.bat'
& $tool sign --ks "$HOME\.android\debug.keystore" --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android --alignment-preserved true --out $out $in
& $tool verify --print-certs $out      # the SHA-256 digest must start with 4b4a3c7e
(Get-FileHash $out -Algorithm SHA256).Hash.ToLower()    # tell the Mac
tailscale file cp $out ojasws-macbook-pro:
```

`apksigner` needs Java. If it finds none: `$env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"`. Nothing in
the repository on the PC changes. The passwords are the public ones of every Android debug key.

**3. This Mac**

```bash
bash tools/perf/check-signed-apk.sh .perf/apk/<sent>.apk ~/Downloads/<sent>-pc.apk   # same contents? right key?
adb -d pull "$(adb -d shell pm path com.tesmaps.app | tr -d '\r' | sed 's/package://')" .perf/apk/installed.apk
```

Then stop streaming in the app (so that Android Auto gets its goodbye), and:

```bash
bash tools/install-apk.sh ~/Downloads/<sent>-pc.apk             # the new one
bash tools/install-apk.sh "$PWD/.perf/apk/installed.apk"        # back to the old one
```

Going back works because all builds have version code 2.

## B. A second app next to the first

A build with another id, for example `com.tesmaps.app.lab`, installs next to the real one with this Mac's key. Old and
new can then take turns without installing again.

| Needs | How |
|---|---|
| Another id | In `android/app/build.gradle.kts`, debug build only: `(findProperty("appIdSuffix") as String?)?.let { applicationIdSuffix = it }`, then `./gradlew :app:assembleDebug -PappIdSuffix=.lab`. Not in the code yet (file of @service) |
| Pairing code, both certificates | Copied on the phone from app to app, see below. They never touch this Mac's disk or screen |
| VPN and permissions | Asked again by the second app. One tap each |
| Free ports (4433, 8443, Android Auto's 5277) | Only one of the two may stream. Stop the old one in its app, not with force-stop |

```bash
for f in shared_prefs/tesmaps_phase0_prefs.xml files/tls/fullchain.pem files/tls/privkey.pem files/headunit/headunit.crt files/headunit/headunit.key; do
  adb -d shell "run-as com.tesmaps.app cat $f | run-as com.tesmaps.app.lab sh -c 'umask 077; mkdir -p $(dirname $f); cat > $f'"
done
```

Open the second app once before (it makes its folders), and stop it while copying. Afterwards uninstall **only**
`com.tesmaps.app.lab`: until then the pairing code and two private keys exist twice on the phone.

Against B: a change to the build only for testing, keys in two places, and the numbers of an app that never drives.

## Checked, and not checked

Checked on this Mac: the build, that signing again keeps the contents and the 16 KB alignment, and that a wrong key is
refused. Not checked: every step on the PC and on the phone, and all of B.
