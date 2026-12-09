#!/usr/bin/env python3
"""Add the Tapo alert code to the Android project that `cap add android` made.

The android folder is generated fresh in the build, so our native code lives in
app/native and this script copies it in and edits the manifest.
Usage: python3 scripts/patch_android.py   (run from the app folder)
"""
import pathlib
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

if "AlertListenerService" not in xml:
    xml = xml.replace("    </application>", service + "    </application>", 1)

if "AlertListenerService" not in xml or "WAKE_LOCK" not in xml or "<queries>" not in xml:
    sys.exit("Manifest edit failed")
manifest.write_text(xml, encoding="utf-8")
print("manifest patched")
