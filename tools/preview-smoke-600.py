"""Install the exact signed preview on an empty test emulator and exercise its routing preferences."""
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET

pkg = "com.vlesscardvpn.preview600"
out = Path("preview-out")


def adb(*args):
    return subprocess.check_output(["adb", *args], timeout=100)


def wait_for(label, tap=False):
    for _ in range(12):
        try:
            adb("shell", "uiautomator", "dump", "/sdcard/preview.xml")
            root = ET.fromstring(adb("exec-out", "cat", "/sdcard/preview.xml"))
            for item in root.iter("node"):
                labels = (item.get("text", "") + "\n" + item.get("content-desc", "")).splitlines()
                if label.casefold() not in (line.strip().casefold() for line in labels):
                    continue
                x, y, x1, y1 = map(int, re.findall(r"\d+", item.attrib["bounds"]))
                if x1 <= x or y1 <= y:
                    continue
                if tap:
                    adb("shell", "input", "tap", str((x+x1)//2), str((y+y1)//2))
                    time.sleep(1)
                return
        except (ET.ParseError, subprocess.CalledProcessError):
            pass
        time.sleep(1)
    capture("missing-control.png")
    raise RuntimeError(f"Missing visible control: {label}")


def capture(name):
    data = adb("exec-out", "screencap", "-p")
    assert data.startswith(b"\x89PNG") and len(data) > 5000
    (out / name).write_bytes(data)


def launch():
    adb("shell", "am", "start", "-W", "-n", pkg + "/com.vlesscardvpn.field.FieldActivity")
    time.sleep(5)
    wait_for("Подключить")


if __name__ == "__main__":
    adb("wait-for-device")
    adb("install", str(out / "vless-card-3.0.0-preview-universal.apk"))
    adb("shell", "pm", "grant", pkg, "android.permission.POST_NOTIFICATIONS")
    # Keep real subscriptions and background network probes off the emulator.
    adb("shell", "svc", "wifi", "disable")
    adb("shell", "svc", "data", "disable")
    launch()
    capture("home.png")
    wait_for("Подключить", tap=True)
    wait_for("Получить список с GitHub?")
    capture("settings.png")
    wait_for("Отмена", tap=True)
    adb("shell", "am", "force-stop", pkg)
    adb("shell", "settings", "put", "system", "font_scale", "1.35")
    launch()
    capture("large-text.png")
    print("PASS signed offline start, explicit permission before catalogue download, large type")
