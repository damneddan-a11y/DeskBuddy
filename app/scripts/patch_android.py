#!/usr/bin/env python3
"""Add the Tapo alert code to the Android project that `cap add android` made.

The android folder is generated fresh in the build, so our native code lives in
app/native and this script copies it in and edits the manifest.
Usage: python3 scripts/patch_android.py   (run from the app folder)
"""
import pathlib
import re
import shutil
import sys

app = pathlib.Path(__file__).resolve().parent.parent
native = app / "native"
main = app / "android" / "app" / "src" / "main"
manifest = main / "AndroidManifest.xml"
java_dir = main / "java" / "com" / "deskbuddy" / "app"

if not manifest.exists() or not java_dir.exists():
    sys.exit("Run `npx cap add android` first")

for src in sorted(native.glob("*.java")):
    shutil.copyfile(src, java_dir / src.name)
    print("copied", src.name)

xml = manifest.read_text(encoding="utf-8")

permissions = [
    "android.permission.WAKE_LOCK",
    "android.permission.SYSTEM_ALERT_WINDOW",
    "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.ACCESS_LOCAL_NETWORK",
]
add = ""
for perm in permissions:
    if perm not in xml:
        add += f'    <uses-permission android:name="{perm}" />\n'
if add:
    xml = xml.replace("</manifest>", add + "</manifest>", 1)

service = """
        <service
            android:name=".AlertListenerService"
            android:label="Deskbuddy alerts"
            android:exported="true"
            android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE">
            <intent-filter>
                <action android:name="android.service.notification.NotificationListenerService" />
            </intent-filter>
        </service>
"""
queries = """    <queries>
        <package android:name="com.tplink.iot" />
        <intent>
            <action android:name="android.intent.action.MAIN" />
            <category android:name="android.intent.category.LAUNCHER" />
        </intent>
    </queries>

"""
if "<queries>" not in xml:
    xml = xml.replace("    <application", queries + "    <application", 1)

camera_activity = """
        <activity
            android:name=".CameraActivity"
            android:exported="false"
            android:launchMode="singleTop"
            android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden|keyboard|uiMode|density"
            android:theme="@android:style/Theme.Black.NoTitleBar.Fullscreen" />
"""
if "AlertListenerService" not in xml:
    xml = xml.replace("    </application>", service + camera_activity + "    </application>", 1)

if "AlertListenerService" not in xml or "WAKE_LOCK" not in xml or "<queries>" not in xml or "CameraActivity" not in xml:
    sys.exit("Manifest edit failed")
manifest.write_text(xml, encoding="utf-8")
print("manifest patched")

# Media3 plays the camera's RTSP stream
gradle = app / "android" / "app" / "build.gradle"
g = gradle.read_text(encoding="utf-8")
if "media3-exoplayer-rtsp" not in g:
    deps = (
        '    implementation "androidx.media3:media3-exoplayer:1.8.0"\n'
        '    implementation "androidx.media3:media3-exoplayer-rtsp:1.8.0"\n'
    )
    marker = "dependencies {\n"
    if marker not in g:
        sys.exit("Could not find the dependencies block in build.gradle")
    g = g.replace(marker, marker + deps, 1)
    gradle.write_text(g, encoding="utf-8")
print("gradle patched")

# Always sign with the key kept in ci/, so each build installs over the last one.
# (The default debug key is generated fresh on every CI run, which is why updates
# were refused with "App not installed".)
keystore = (app.parent / "ci" / "debug.keystore").as_posix()
if not (app.parent / "ci" / "debug.keystore").exists():
    sys.exit("ci/debug.keystore is missing")
g = gradle.read_text(encoding="utf-8")
if "deskbuddy-signing" not in g:
    block = (
        "android {\n"
        "    // deskbuddy-signing\n"
        "    signingConfigs {\n"
        "        debug {\n"
        f'            storeFile file("{keystore}")\n'
        '            storePassword "android"\n'
        '            keyAlias "androiddebugkey"\n'
        '            keyPassword "android"\n'
        "        }\n"
        "    }\n"
    )
    g, n = re.subn(r"^android \{\n", lambda m: block, g, count=1, flags=re.M)
    if n != 1:
        sys.exit("Could not add the signing key to build.gradle")
    gradle.write_text(g, encoding="utf-8")
print("signing patched")
