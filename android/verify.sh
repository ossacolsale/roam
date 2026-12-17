#!/usr/bin/env bash
# Run from the repository root. SIGNER_SHA256 is the pinned release cert (hex).
set -euo pipefail
apk=${1:?APK required}
kind=${2:?debug, unsigned or signed}
bt="$ANDROID_HOME/build-tools/35.0.0"
read -r version code < <(python3 android/version.py)
app=it.ossacolsale.roam
case "$kind" in
  debug) app+=.dev ;;
  unsigned) ;;
  signed) : "${SIGNER_SHA256:?Missing release certificate digest}" ;;
  *) exit 2 ;;
esac
"$bt/zipalign" -c -P 16 4 "$apk"
badging=$("$bt/aapt" dump badging "$apk")
grep -Fq "package: name='$app' versionCode='$code' versionName='$version'" <<< "$badging"
grep -Fxq "sdkVersion:'26'" <<< "$badging"
grep -Fxq "targetSdkVersion:'28'" <<< "$badging"
grep -Fxq "native-code: 'arm64-v8a'" <<< "$badging"
if [[ $kind == debug ]]; then
    grep -q '^application-debuggable' <<< "$badging"
elif grep -q '^application-debuggable' <<< "$badging"; then
    echo "Debug APK rejected" >&2
    exit 1
fi
tree=$("$bt/aapt" dump xmltree "$apk" AndroidManifest.xml)
for flag in allowBackup extractNativeLibs usesCleartextTraffic; do
    grep -Eq "android:$flag[(].*[)]=[(]type 0x12[)]0x0$" <<< "$tree"
done
service=$(grep -A 3 'E: service ' <<< "$tree")
grep -Fq '="it.ossacolsale.roam.MonitorService"' <<< "$service"
grep -Eq 'android:exported[(].*[)]=[(]type 0x12[)]0x0$' <<< "$service"
permissions=$("$bt/aapt" dump permissions "$apk" | sed -n "s/^uses-permission[^:]*: name='\([^']*\)'.*/\1/p" | LC_ALL=C sort)
diff -u <(printf 'android.permission.%s\n' ACCESS_COARSE_LOCATION ACCESS_FINE_LOCATION ACCESS_WIFI_STATE CHANGE_WIFI_STATE FOREGROUND_SERVICE POST_NOTIFICATIONS) <(echo "$permissions")
if [[ $kind == unsigned ]]; then
    if "$bt/apksigner" verify "$apk" >/dev/null 2>&1; then
        echo "Expected unsigned APK" >&2
        exit 1
    fi
else
    certs=$("$bt/apksigner" verify --verbose --print-certs "$apk")
    grep -qE '^Verified using v[23] scheme .*: true$' <<< "$certs"
    if [[ $kind == signed ]]; then
        digest=$(sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p' <<< "$certs")
        [[ $digest =~ ^[0-9a-f]{64}$ && $digest == "${SIGNER_SHA256,,}" ]]
    fi
fi
python3 - "$apk" <<'PY'
import subprocess, sys, tempfile, zipfile

with zipfile.ZipFile(sys.argv[1]) as apk:
    if apk.testzip() or len(set(apk.namelist())) != len(apk.namelist()):
        raise SystemExit("Corrupt or duplicate ZIP entries")
    libs = [n for n in apk.namelist() if n.startswith("lib/") and n.endswith(".so")]
    if libs != ["lib/arm64-v8a/libroam_android.so"] or apk.getinfo(libs[0]).compress_type:
        raise SystemExit("Expected one uncompressed arm64 library")
    if "classes.dex" not in apk.namelist():
        raise SystemExit("Missing dex")
    with tempfile.NamedTemporaryFile() as f:
        f.write(apk.read(libs[0]))
        f.flush()
        out = subprocess.check_output(["readelf", "-hlW", f.name], text=True)
        loads = [int(l.split()[-1], 0) for l in out.splitlines() if l.strip().startswith("LOAD ")]
        if "AArch64" not in out or not loads or min(loads) < 16384:
            raise SystemExit("Wrong ELF architecture or alignment")
PY
echo "Verified $app $version ($code), arm64-v8a, 16 KiB, $kind"
