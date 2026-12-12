#!/usr/bin/env python3
"""Deskbuddy helper

Small HTTP service for the Windows PC. The Deskbuddy phone app talks to it over
the home Wi-Fi to:
  - list and switch the default audio output device, set volume, mute
  - switch the screen mode (PC only, duplicate, extend, second screen only)
  - list the cameras, which are served by go2rtc (started and configured here)

Standard library only. Audio uses the AudioDeviceCmdlets PowerShell module,
which is installed automatically on first run. Run with --demo to try it on any
machine without touching audio or screens.
"""

import argparse
import atexit
import hmac
import json
import os
import re
import secrets
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

IS_WIN = os.name == "nt"
NO_WINDOW = 0x08000000 if IS_WIN else 0
FROZEN = getattr(sys, "frozen", False)
BASE = Path(sys.executable).parent if FROZEN else Path(__file__).resolve().parent
CONFIG_PATH = BASE / "config.json"
GO2RTC_EXE = BASE / ("go2rtc.exe" if IS_WIN else "go2rtc")
GO2RTC_YAML = BASE / "go2rtc.yaml"
GO2RTC_ZIP_URL = "https://github.com/AlexxIT/go2rtc/releases/latest/download/go2rtc_win64.zip"

DEMO = False

DEFAULT_CONFIG = {
    "port": 8765,
    "go2rtc_port": 1984,
    "token": "",
    "cameras": [
        {"name": "Front Door", "ip": "", "username": "", "password": ""},
        {"name": "Driveway", "ip": "", "username": "", "password": ""},
    ],
}

SCREEN_MODES = {
    "internal": "/internal",  # PC screen only
    "clone": "/clone",        # duplicate
    "extend": "/extend",      # extend
    "external": "/external",  # second screen only
}

DEVICE_ID_RE = re.compile(r"^[{}0-9A-Fa-f.\-]+$")


class HelperError(Exception):
    pass


def log(msg):
    print(time.strftime("%H:%M:%S"), msg, flush=True)


# ---------------------------------------------------------------- config

def load_config():
    if not CONFIG_PATH.exists():
        cfg = json.loads(json.dumps(DEFAULT_CONFIG))
        cfg["token"] = secrets.token_hex(6)
        CONFIG_PATH.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
        log(f"Created {CONFIG_PATH}. Add your camera details there, then restart.")
        return cfg
    cfg = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
    changed = False
    for key, value in DEFAULT_CONFIG.items():
        if key not in cfg:
            cfg[key] = value
            changed = True
    if not cfg.get("token"):
        cfg["token"] = secrets.token_hex(6)
        changed = True
    if changed:
        CONFIG_PATH.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
    return cfg


def slugify(name, index):
    slug = re.sub(r"[^a-z0-9]+", "_", name.lower()).strip("_")
    return slug or f"cam{index + 1}"


def camera_streams(cam, index):
    """Return (slug, main_url, sub_url or None) for one camera entry."""
    slug = slugify(cam.get("name", ""), index)
    override = (cam.get("rtsp") or "").strip()
    if override:
        main = override
        sub = override[: -len("/stream1")] + "/stream2" if override.endswith("/stream1") else None
        return slug, main, sub
    ip = (cam.get("ip") or "").strip()
    if not ip:
        return None
    user = urllib.parse.quote(cam.get("username", ""), safe="")
    pw = urllib.parse.quote(cam.get("password", ""), safe="")
    base = f"rtsp://{user}:{pw}@{ip}:554"
    return slug, f"{base}/stream1", f"{base}/stream2"


def active_cameras(cfg):
    out = []
    for i, cam in enumerate(cfg.get("cameras", [])):
        s = camera_streams(cam, i)
        if s:
            out.append((cam.get("name") or f"Camera {i + 1}", *s))
    return out


# ---------------------------------------------------------------- go2rtc

_go2rtc_proc = None


def download_go2rtc():
    log("Downloading go2rtc (camera streaming) ...")
    tmp = BASE / "go2rtc_download.zip"
    try:
        urllib.request.urlretrieve(GO2RTC_ZIP_URL, tmp)
        with zipfile.ZipFile(tmp) as z:
            # The release names the file go2rtc_windows_amd64.exe, so take
            # whichever .exe is in the zip rather than matching a fixed name.
            exes = [n for n in z.namelist() if n.lower().endswith(".exe")]
            if not exes:
                raise HelperError("no .exe found in the go2rtc download")
            GO2RTC_EXE.write_bytes(z.read(exes[0]))
    finally:
        try:
            tmp.unlink()
        except OSError:
            pass


def start_go2rtc(cfg):
    global _go2rtc_proc
    cams = active_cameras(cfg)
    if not cams:
        log("No cameras set up in config.json, camera views are off.")
        return
    lines = ["api:", f'  listen: ":{int(cfg["go2rtc_port"])}"', "streams:"]
    # The normal streams ignore the camera's audio (#media=video), so several
    # cameras on screen are silent. The _audio stream keeps the sound.
    for _name, slug, main, sub in cams:
        lines.append(f'  {slug}: "{main}#media=video"')
        lines.append(f'  {slug}_audio: "{main}"')
        if sub:
            lines.append(f'  {slug}_sub: "{sub}#media=video"')
    GO2RTC_YAML.write_text("\n".join(lines) + "\n", encoding="utf-8")
    if not GO2RTC_EXE.exists():
        if not IS_WIN:
            log("go2rtc not found beside the helper, camera views are off.")
            return
        try:
            download_go2rtc()
        except Exception as exc:  # network, zip, disk
            log(f"Could not get go2rtc: {exc}. Download go2rtc_win64.zip from "
                "github.com/AlexxIT/go2rtc/releases and put go2rtc.exe beside this program.")
            return
    stop_old_go2rtc()
    logfile = open(BASE / "go2rtc.log", "wb")
    _go2rtc_proc = subprocess.Popen(
        [str(GO2RTC_EXE), "-config", str(GO2RTC_YAML)],
        cwd=str(BASE), creationflags=NO_WINDOW,
        stdout=logfile, stderr=subprocess.STDOUT,
    )
    atexit.register(stop_go2rtc)
    watch_console_close()
    time.sleep(1.5)
    if _go2rtc_proc.poll() is not None:
        log("go2rtc stopped straight after starting. See go2rtc.log beside this program.")
        return
    log(f"Camera streaming started for {len(cams)} camera(s).")


def stop_go2rtc():
    proc = _go2rtc_proc
    if proc is not None and proc.poll() is None:
        try:
            proc.terminate()
        except OSError:
            pass


def stop_old_go2rtc():
    """An old go2rtc left running (for example after closing this window) keeps
    the ports and the old camera logins, so the new one cannot start properly."""
    if not IS_WIN:
        return
    try:
        r = subprocess.run(["taskkill", "/F", "/IM", GO2RTC_EXE.name], capture_output=True,
                           timeout=10, creationflags=NO_WINDOW)
        if r.returncode == 0:
            log("Stopped an old go2rtc that was still running.")
            time.sleep(1)
    except Exception:  # nothing to stop, or taskkill unavailable
        pass


_console_handler = None


def watch_console_close():
    """Closing the console window kills this program without cleaning up, which
    used to leave go2rtc running. Stop it when the window is closed."""
    global _console_handler
    if not IS_WIN or _console_handler is not None:
        return
    try:
        import ctypes
        handler_type = ctypes.WINFUNCTYPE(ctypes.c_int, ctypes.c_uint)

        def on_event(_event):
            stop_go2rtc()
            return 0  # carry on with the normal shutdown

        _console_handler = handler_type(on_event)
        ctypes.windll.kernel32.SetConsoleCtrlHandler(_console_handler, 1)
    except Exception:
        pass


# ---------------------------------------------------------------- PowerShell

PS_LOCK = threading.Lock()


def psq(text):
    return str(text).replace("'", "''")


def ps(script, timeout=30, need_module=True):
    prefix = "[Console]::OutputEncoding=[Text.Encoding]::UTF8; $ErrorActionPreference='Stop'; "
    if need_module:
        prefix += "Import-Module AudioDeviceCmdlets; "
    with PS_LOCK:
        try:
            r = subprocess.run(
                ["powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                 "-Command", prefix + script],
                capture_output=True, timeout=timeout, creationflags=NO_WINDOW,
            )
        except subprocess.TimeoutExpired:
            raise HelperError("PowerShell timed out")
    out = r.stdout.decode("utf-8", "replace").strip()
    if r.returncode != 0:
        err = r.stderr.decode("utf-8", "replace").strip()
        raise HelperError(err[:300] or "PowerShell failed")
    return out


def ensure_audio_module():
    try:
        out = ps("(Get-Module -ListAvailable AudioDeviceCmdlets | Measure-Object).Count", need_module=False)
        if out.strip() not in ("", "0"):
            return
        log("Installing the AudioDeviceCmdlets PowerShell module (one off) ...")
        ps("Install-PackageProvider -Name NuGet -MinimumVersion 2.8.5.201 -Force -Scope CurrentUser | Out-Null; "
           "Install-Module -Name AudioDeviceCmdlets -Scope CurrentUser -Force",
           timeout=180, need_module=False)
        log("Audio module installed.")
    except HelperError as exc:
        log(f"Could not set up the audio module: {exc}")


# ---------------------------------------------------------------- audio

_demo_audio = {
    "devices": [
        {"id": "{0.0.0.00000000}.{aaaaaaaa-0000-0000-0000-000000000001}", "name": "Speakers (Demo)", "default": True},
        {"id": "{0.0.0.00000000}.{aaaaaaaa-0000-0000-0000-000000000002}", "name": "Headset (Demo)", "default": False},
        {"id": "{0.0.0.00000000}.{aaaaaaaa-0000-0000-0000-000000000003}", "name": "Monitor (Demo)", "default": False},
    ],
    "volume": 35,
    "muted": False,
}

AUDIO_STATE_PS = (
    "$devs = @(Get-AudioDevice -List | Where-Object { $_.Type -eq 'Playback' } | "
    "ForEach-Object { @{ id = $_.ID; name = $_.Name; default = [bool]$_.Default } }); "
    "$vol = Get-AudioDevice -PlaybackVolume; "
    "$mute = Get-AudioDevice -PlaybackMute; "
    "@{ devices = $devs; volume = \"$vol\"; muted = [bool]$mute } | ConvertTo-Json -Depth 4 -Compress"
)


def audio_state():
    if DEMO:
        return json.loads(json.dumps(_demo_audio))
    data = json.loads(ps(AUDIO_STATE_PS))
    m = re.search(r"\d+(?:[.,]\d+)?", str(data.get("volume", "")))
    volume = round(float(m.group(0).replace(",", "."))) if m else None
    return {
        "devices": data.get("devices") or [],
        "volume": volume,
        "muted": bool(data.get("muted")),
    }


def audio_set_default(device_id):
    if not isinstance(device_id, str) or not DEVICE_ID_RE.match(device_id):
        raise HelperError("Bad device id")
    if DEMO:
        for d in _demo_audio["devices"]:
            d["default"] = d["id"] == device_id
        return
    ps(f"Set-AudioDevice -ID '{psq(device_id)}' | Out-Null")


def audio_set_volume(level):
    try:
        level = max(0, min(100, int(round(float(level)))))
    except (TypeError, ValueError):
        raise HelperError("Bad volume")
    if DEMO:
        _demo_audio["volume"] = level
        return
    ps(f"Set-AudioDevice -PlaybackVolume {level} | Out-Null")


def audio_set_mute(muted):
    if DEMO:
        _demo_audio["muted"] = (not _demo_audio["muted"]) if muted is None else bool(muted)
        return
    if muted is None:
        ps("$m = Get-AudioDevice -PlaybackMute; Set-AudioDevice -PlaybackMute (-not $m) | Out-Null")
    else:
        ps(f"Set-AudioDevice -PlaybackMute ${'true' if muted else 'false'} | Out-Null")


# ---------------------------------------------------------------- screen

_last_screen = None

# Windows keeps the current display arrangement as a topology number:
# 1 PC screen only, 2 duplicate, 4 extend, 8 second screen only.
TOPOLOGY_NAMES = {1: "internal", 2: "clone", 4: "extend", 8: "external"}
TOPOLOGY_PS = (
    "Add-Type -TypeDefinition 'using System; using System.Runtime.InteropServices; "
    "public static class DbTopo { "
    "[DllImport(\"user32.dll\")] static extern int GetDisplayConfigBufferSizes(uint f, out uint p, out uint m); "
    "[DllImport(\"user32.dll\")] static extern int QueryDisplayConfig(uint f, ref uint p, IntPtr pa, ref uint m, IntPtr ma, out uint t); "
    "public static int Get() { uint p, m, t; if (GetDisplayConfigBufferSizes(4, out p, out m) != 0) return -1; "
    "IntPtr pa = Marshal.AllocHGlobal((int)(p * 128 + 128)); IntPtr ma = Marshal.AllocHGlobal((int)(m * 128 + 128)); "
    "try { return QueryDisplayConfig(4, ref p, pa, ref m, ma, out t) == 0 ? (int)t : -1; } "
    "finally { Marshal.FreeHGlobal(pa); Marshal.FreeHGlobal(ma); } } }'; [DbTopo]::Get()"
)


def set_screen(mode):
    global _last_screen
    if mode not in SCREEN_MODES:
        raise HelperError("Unknown screen mode")
    _last_screen = mode
    if DEMO or not IS_WIN:
        log(f"(demo) screen mode {mode}")
        return
    subprocess.run(["DisplaySwitch.exe", SCREEN_MODES[mode]], timeout=15, creationflags=NO_WINDOW)


def screen_current():
    """The current screen mode, or the last one set from the app if Windows will not say."""
    if DEMO or not IS_WIN:
        return _last_screen
    try:
        out = ps(TOPOLOGY_PS, timeout=15, need_module=False)
        mode = TOPOLOGY_NAMES.get(int(out.strip().splitlines()[-1]))
    except (HelperError, ValueError, IndexError):
        mode = None
    return mode or _last_screen


# ---------------------------------------------------------------- app settings backup

SETTINGS_PATH = BASE / "app_settings.json"


def settings_read():
    try:
        data = json.loads(SETTINGS_PATH.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def settings_write(data):
    if not isinstance(data, dict):
        raise HelperError("Settings must be an object")
    SETTINGS_PATH.write_text(json.dumps(data, indent=2), encoding="utf-8")


# ---------------------------------------------------------------- HTTP

class Handler(BaseHTTPRequestHandler):
    server_version = "Deskbuddy"
    cfg = {}

    def log_message(self, fmt, *args):
        pass

    def _cors(self):
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "X-Token, Content-Type")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Private-Network", "true")

    def _send(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self._cors()
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _authed(self):
        given = self.headers.get("X-Token", "")
        if not given:
            query = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
            given = (query.get("t") or [""])[0]
        ok = hmac.compare_digest(given.encode(), str(self.cfg["token"]).encode())
        if not ok:
            time.sleep(0.5)
        return ok

    def _body(self, limit=4096):
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = 0
        if length <= 0 or length > limit:
            return {}
        try:
            return json.loads(self.rfile.read(length).decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            raise HelperError("Bad JSON")

    def do_OPTIONS(self):
        self.send_response(204)
        self._cors()
        self.send_header("Content-Length", "0")
        self.end_headers()

    def _route(self, method):
        path = urllib.parse.urlparse(self.path).path
        if path == "/" and method == "GET":
            return self._send(200, {"name": "deskbuddy-helper", "ok": True})
        if not self._authed():
            return self._send(401, {"error": "Wrong token"})
        try:
            if method == "GET" and path == "/api/ping":
                return self._send(200, {"ok": True})
            if method == "GET" and path == "/api/info":
                cams = [{"name": n, "main": slug, "audio": slug + "_audio",
                         "sub": slug + "_sub" if sub else slug}
                        for n, slug, _main, sub in active_cameras(self.cfg)]
                return self._send(200, {
                    "cameras": cams,
                    "go2rtc_port": int(self.cfg["go2rtc_port"]),
                    "demo": DEMO,
                })
            if method == "GET" and path == "/api/audio":
                return self._send(200, audio_state())
            if method == "POST" and path == "/api/audio/default":
                audio_set_default(self._body().get("id"))
                return self._send(200, {"ok": True})
            if method == "POST" and path == "/api/audio/volume":
                audio_set_volume(self._body().get("level"))
                return self._send(200, {"ok": True})
            if method == "POST" and path == "/api/audio/mute":
                body = self._body()
                audio_set_mute(body["muted"] if "muted" in body else None)
                return self._send(200, {"ok": True})
            if method == "GET" and path == "/api/screen":
                return self._send(200, {"mode": screen_current()})
            if method == "GET" and path == "/api/settings":
                return self._send(200, {"settings": settings_read()})
            if method == "POST" and path == "/api/settings":
                settings_write(self._body(65536).get("settings"))
                return self._send(200, {"ok": True})
            if method == "POST" and path == "/api/screen":
                set_screen(self._body().get("mode"))
                return self._send(200, {"ok": True})
            return self._send(404, {"error": "Not found"})
        except HelperError as exc:
            log(f"{method} {path}: {exc}")
            return self._send(400, {"error": str(exc)})
        except Exception as exc:  # never kill the server on one bad call
            log(f"{method} {path} failed: {exc!r}")
            return self._send(500, {"error": "Helper error"})

    def do_GET(self):
        self._route("GET")

    def do_POST(self):
        self._route("POST")


# ---------------------------------------------------------------- startup shortcut

def startup_link():
    return (Path(os.environ.get("APPDATA", "")) / "Microsoft" / "Windows" / "Start Menu"
            / "Programs" / "Startup" / "Deskbuddy Helper.lnk")


def install_startup():
    if not (IS_WIN and FROZEN):
        print("Run this from deskbuddy-helper.exe on Windows.")
        return
    link = startup_link()
    ps("$s=(New-Object -ComObject WScript.Shell).CreateShortcut('%s'); $s.TargetPath='%s'; "
       "$s.WorkingDirectory='%s'; $s.WindowStyle=7; $s.Save()"
       % (psq(link), psq(sys.executable), psq(BASE)), need_module=False)
    print(f"Added to Windows startup: {link}")


def remove_startup():
    link = startup_link()
    if link.exists():
        link.unlink()
        print("Removed from Windows startup.")
    else:
        print("Not in Windows startup.")


# ---------------------------------------------------------------- main

def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def main():
    global DEMO
    ap = argparse.ArgumentParser(description="Deskbuddy PC helper")
    ap.add_argument("--demo", action="store_true", help="fake audio and screen, for testing")
    ap.add_argument("--port", type=int, help="override the port in config.json")
    ap.add_argument("--install-startup", action="store_true", help="start with Windows")
    ap.add_argument("--remove-startup", action="store_true", help="stop starting with Windows")
    args = ap.parse_args()

    if args.install_startup:
        return install_startup()
    if args.remove_startup:
        return remove_startup()

    DEMO = args.demo
    cfg = load_config()
    if args.port:
        cfg["port"] = args.port
    Handler.cfg = cfg

    if IS_WIN and not DEMO:
        ensure_audio_module()
    if not DEMO:
        start_go2rtc(cfg)

    server = ThreadingHTTPServer(("0.0.0.0", int(cfg["port"])), Handler)
    server.daemon_threads = True
    print()
    print("Deskbuddy helper is running" + (" (demo mode)" if DEMO else ""))
    print(f"  Address in the app:  {lan_ip()}:{cfg['port']}")
    print(f"  Token in the app:    {cfg['token']}")
    print("  Leave this window open (minimised is fine).")
    print()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
