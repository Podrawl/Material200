#!/usr/bin/env bash
# Runs inside the emulator: installs the APK, opens the Recents screen and prints what it sees.
APK=app/build/outputs/apk/debug/app-debug.apk
PKG=me.zhanghai.android.files.mod
adb install -r "$APK"
adb shell appops set "$PKG" MANAGE_EXTERNAL_STORAGE allow
adb shell "mkdir -p /sdcard/Download/Jogo && for i in 1 2 3 4 5 6; do dd if=/dev/zero of=/sdcard/Download/Jogo/f\$i.bin bs=1024 count=2048; done; dd if=/dev/zero of=/sdcard/Download/video.mp4 bs=1024 count=20480"
adb shell am start -n "$PKG/me.zhanghai.android.files.recents.RecentsActivity"
sleep 25
adb shell uiautomator dump /sdcard/ui.xml
adb pull /sdcard/ui.xml ui.xml
python3 - <<'PY'
import xml.etree.ElementTree as ET
print("----UIBEGIN")
for n in ET.parse("ui.xml").iter("node"):
    print(n.get("class"), "|", n.get("text"), "|", n.get("bounds"))
print("----UIEND")
PY
adb exec-out screencap -p > shot.png
convert shot.png -resize 30% -quality 55 shot.jpg
echo "----B64BEGIN"
base64 -w0 shot.jpg
echo
echo "----B64END"
adb logcat -d -s AndroidRuntime:E | tail -40
