# Deskbuddy

An Android app for quick camera views and PC controls, plus a small Windows helper that does the work on the PC.

- Camera tiles for the Tapo cameras. Tap one to go full screen. Android app only: a direct view that plays the cameras without the PC.
- Choose the PC audio output, set the volume, mute.
- Switch the PC screen mode: PC screen only, duplicate, extend, second screen only.
- Six themes (Midnight, Daylight, Black, Terminal, Sunset, Glass) plus button size, camera columns and which section sits on top. All under Settings and applied straight away.

## How it fits together

The phone app talks over your home Wi-Fi to the helper running on the PC. The helper changes audio and screens, and runs go2rtc, which turns the Tapo RTSP streams into something the phone can play. Nothing leaves your network.

## Getting the builds

Every push to `main` builds both files. Go to the repo's **Releases** page and open **Latest build**:

- `deskbuddy.apk` for the phone
- `deskbuddy-helper.exe` for the PC

To build without pushing, use Actions, Build, Run workflow.

## Set up the PC helper

1. Put `deskbuddy-helper.exe` in its own folder, for example `C:\Deskbuddy`.
2. Run it once. It creates `config.json` beside it and shows a token. Close it.
3. Open `config.json` and fill in the cameras. Use the camera account you made in the Tapo app (Camera Settings, Advanced Settings, Camera Account), not your Tapo login:

   ```json
   { "name": "Front Door", "ip": "192.168.1.20", "username": "camuser", "password": "campass" }
   ```

   Give the cameras fixed addresses in your router so they do not move.
4. Run the helper again. On first run it downloads go2rtc and the audio PowerShell module (AudioDeviceCmdlets), which takes a minute. Allow it through the Windows firewall for private networks when asked.
5. The window shows an address and token. Keep it open, minimised is fine.

To start it with Windows, run `deskbuddy-helper.exe --install-startup` from a command prompt in that folder. `--remove-startup` undoes it.

Windows may show a SmartScreen warning because the file is not signed. Choose More info, then Run anyway.

## Set up the phone

1. Open the Releases page on the phone, download `deskbuddy.apk` and open it. Allow installs from that browser if asked.
2. Open Deskbuddy, enter the helper address and token, tap Save and test.
3. Later builds install over the top and keep your settings.

The phone and PC need to be on the same Wi-Fi. The PC needs a fixed address in your router, or the app will lose it after a restart.

## Tapo alerts (open the camera when someone is at the door)

The Android app can watch for the Tapo app's notification, for example `"Front Door": Person was detected at 11:58:40`, and open that camera full screen. It needs the Tapo app on the same phone, signed in to an account that can see the cameras, with person alerts switched on.

Set it up under Settings, Tapo alerts, and work down the three buttons:

1. **Allow notification access.** Turn on Deskbuddy. If the switch is greyed out, go to Android settings, Apps, Deskbuddy, the three dots, Allow restricted settings, then try again.
2. **Allow display over other apps.** Lets the app come to the front when it is not already open.
3. **Allow background running.** Stops the phone shutting the app down. On Huawei phones also set Deskbuddy to manage manually in battery settings and allow auto start.

Then check the camera names. The default reacts to `Front Door` and the word `person`, and the camera name has to match the name in the Tapo app and in `config.json`. Use Send a test alert to check the screen side. The app goes back to the normal view after 15 seconds, 30 seconds, a minute, or stays put, as you choose.

If the PC is off, or the helper is not running, Deskbuddy has no PC video to show. By default it then plays the camera **directly from the camera** over your home Wi-Fi, full screen, with no PC and no Tapo app involved. You can instead choose to open the Tapo app (what tapping the Tapo notification would do) or to do nothing.

Set up the direct view under Settings, Tapo alerts, Direct camera view. For each camera enter a name (matching the Tapo app), its IP address and the camera account from the Tapo app (Camera Settings, Advanced Settings, Camera Account), not your Tapo login. Give the cameras fixed addresses in your router. The password cannot contain `:`, `/` or `@`. The details stay on the phone. The picture can be Sharp (the main stream) or Fast start (the small stream). Buttons for each camera also appear on the main screen for a quick look any time. The phone must be on the home Wi-Fi.

While the direct view connects it shows a short log at the bottom of the screen (is the camera reachable, which stream, what the player is doing). If the sharp stream gives no picture in 10 seconds it tries the small one. If it cannot connect, the log says why, which helps when something is set up wrong.

How quickly it opens depends on how quickly Tapo sends the notification, which is usually a few seconds. When the app is already on the screen it switches straight away. The app only shows over the lock screen for a minute after an alert.

## Notes

- Camera tiles use the small stream (`stream2`) and switch to the full quality stream (`stream1`) when expanded. Streams stop when the app is in the background.
- Audio volume and mute apply to the current default output device.
- The helper has no encryption, so keep it on your home network and do not forward its port.
- The signing key in `ci/` is a throwaway debug key, kept so each build installs over the last. Fine for a personal sideloaded app.
- Helper test mode: `python helper/deskbuddy_helper.py --demo` fakes audio and screens so you can try the app without touching the PC.

## Layout

```
app/        Capacitor web app (www/ is the screens, native/ is the Android alert code)
helper/     Windows helper (Python, standard library only)
ci/         Fixed signing key
.github/    Build workflow
```

## If the camera stays on "Connecting" or the phone cannot reach the PC

0. On Android 17 and newer, Deskbuddy must be allowed local network access or every camera and PC connection times out. Accept the prompt when it appears, or tap Allow local network access in Settings. If there is no prompt: Android settings, Apps, Deskbuddy, Permissions, Nearby devices, Allow.
1. Delete older Deskbuddy APKs from Downloads before installing a new one, then check the build number at the bottom of Settings matches the latest release.
2. A VPN (the key icon in the status bar) can hide your home network from the phone. Deskbuddy now sends its own traffic over Wi-Fi while a VPN is on, but pausing the VPN is the quickest test.
3. In Settings, tap Test network. It checks the PC helper (port 8765), the PC camera streams (1984) and each camera (554) and shows OK or the error.
4. If the PC checks fail but the helper is running, allow TCP 8765 and 1984 through Windows Firewall on private networks.
