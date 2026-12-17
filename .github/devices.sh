#!/usr/bin/env bash
PKG=bot.paradox.downloader.app
mkdir -p shots
n=0
shot() { n=$((n+1)); adb exec-out screencap -p > "shots/$(printf %02d $n)-$1.png" 2>/dev/null; }
check() {
  if adb logcat -d -b crash | grep -q "$PKG"; then
    echo "::error::app crashed after: $1"
    adb logcat -d -b crash | head -80
    shot "crash"
    exit 1
  fi
}
dump() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb pull /sdcard/u.xml u.xml >/dev/null 2>&1; }
# find <mode> <text>: mode exact|contains|id ; prints "x y" of the first match
find_xy() {
  dump
  python3 - "$1" "$2" <<'PY'
import sys,re
import xml.etree.ElementTree as ET
mode,q=sys.argv[1],sys.argv[2].lower()
try:
    root=ET.parse('u.xml')
except Exception:
    sys.exit(0)
for e in root.iter('node'):
    t=(e.get('text') or '').strip().lower(); d=(e.get('content-desc') or '').strip().lower(); r=(e.get('resource-id') or '').lower()
    ok=(mode=='exact' and q in (t,d)) or (mode=='contains' and (q in t or q in d)) or (mode=='id' and r.endswith('/'+q))
    if ok:
        x1,y1,x2,y2=map(int,re.findall(r'\d+',e.get('bounds')))
        print((x1+x2)//2,(y1+y2)//2); break
PY
}
tap() { # tap <mode> <text>
  local xy; xy=$(find_xy "$1" "$2")
  if [ -z "$xy" ]; then echo "-- not on screen: $2"; shot "missing-$(echo "$2" | tr -c 'A-Za-z0-9' _)"; return 1; fi
  adb shell input tap $xy; sleep 2
}
visible() { find_xy "$1" "$2" | grep -q .; }
step() { echo "=== $1"; }

# Small copies of the screenshots in the log, for reading a run without downloading its files.
trap 'for f in shots/*.png; do echo "SHOT $(basename "$f" .png)"; convert "$f" -resize 300x -colors 32 png8:- | base64 -w 180 | sed "s/^/S:/"; done' EXIT

# fails the run with a message
die() { echo "::error::$1"; shot failed; echo "on screen:"; grep -oE '(text|content-desc)="[^"]+"' u.xml | sort -u; adb logcat -d | grep -E "bot.paradox|FATAL|System.err" | tail -25; exit 1; }
expect() { for _ in 1 2 3 4 5 6; do visible contains "$1" && return 0; sleep 3; done; die "not on screen: $1"; }
sh_() { adb shell "$@" | tr -d '\r'; }

adb root; sleep 5; adb wait-for-device
# A stand-in for Tailscale: one interface and address for the phone, another for the computer.
sh_ "ip link add tun9 type dummy 2>&1 || ip tuntap add dev tun9 mode tun 2>&1; ip addr add 100.100.1.1/32 dev tun9; ip link set tun9 up; ip link add pc0 type dummy; ip addr add 100.100.1.2/32 dev pc0; ip link set pc0 up; ip addr show tun9"

sh_ "wm size 1080x2340; wm density 420"; sleep 3
T=/data/local/tmp/pc
KEY=ABCD-EFGH-JKMN-PQRS
head -c 30000000 /dev/urandom > big.bin
echo "from the phone" > phone.txt
echo "from the computer" > computer.html
adb shell mkdir -p $T/home/Photos $T/cfg
adb push got/desktop/downloader-ultra_*_linux-amd64 $T/du >/dev/null
adb push big.bin $T/home/big.bin >/dev/null
adb push computer.html "$T/home/computer file 100%.html" >/dev/null
adb push big.bin $T/home/Photos/inside.bin >/dev/null
adb push phone.txt "/sdcard/Documents/phone file.txt" >/dev/null
adb push big.bin /sdcard/Download/big.bin >/dev/null
adb shell chmod 755 $T/du
pc() { adb shell "cd $T && HOME=$T/home ULTRA_CONFIG=$T/cfg ULTRA_ADDR=100.100.1.2 ./du $*" | tr -d '\r'; }
pc key $KEY
adb shell "cd $T && HOME=$T/home ULTRA_CONFIG=$T/cfg ULTRA_ADDR=100.100.1.2 nohup ./du run >$T/log 2>&1 &" &
sleep 3; sh_ cat $T/log

adb install -r got/apks/*arm64-v8a.apk || die "install"
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb shell dumpsys deviceidle whitelist +$PKG >/dev/null
adb logcat -c
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
sleep 12; check "launch"
tap exact Later # the WhatsApp channel invite on a first start

step "add the computer"
tap exact Devices; sleep 2; shot devices-empty; check "Devices tab"
tap exact "Add device"; tap id first; adb shell input text 100.100.1.2; tap exact Add; sleep 3
shot add-other-key; expect "different key"
adb shell input text $KEY # the key field has the focus now; shot add-filled; tap exact Add; sleep 5
shot devices-list; check "add device"; expect "Online"

step "browse and download"
tap contains "Linux"; sleep 2; shot places; expect "Whole disk"
tap exact Home; sleep 2; shot folder; expect "big.bin"
tap exact "Download big.bin"; sleep 2; shot downloading
tap exact "Download computer file 100%.html"; sleep 2
tap exact Photos; expect "inside.bin"
tap exact "Download this folder"; shot zip-dialog; tap exact Download; sleep 12
tap exact Downloads; shot downloads; check "downloads"
D="/sdcard/Download/Downloader Ultra"
sh_ "ls -la '$D'"
adb pull "$D/big.bin" a.bin >/dev/null && cmp a.bin big.bin || die "big.bin differs"
adb pull "$D/computer file 100%.html" a.html >/dev/null && cmp a.html computer.html || { adb pull "$D/computer file 100_.html" a.html >/dev/null && cmp a.html computer.html; } || die "html differs"
adb pull "$D/Photos.zip" a.zip >/dev/null && unzip -p a.zip Photos/inside.bin | cmp - big.bin || die "zip differs"
echo "computer -> phone OK"

step "back through the folders"
tap exact Devices; adb shell input keyevent 4; sleep 2; expect "computer file"
adb shell input keyevent 4; sleep 2; expect "Whole disk"; adb shell input keyevent 4; sleep 4; expect "Share this phone"

step "share the phone"
tap contains "Share this phone"; shot share-ask; expect "all files"
tap exact "Not now"
adb shell appops set $PKG MANAGE_EXTERNAL_STORAGE allow
sleep 2
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 4
tap exact Devices; sleep 4
tap contains "Share this phone"; sleep 4; shot sharing; check "share"
expect "Your devices can open"
sh_ "dumpsys activity services $PKG | grep -E 'ShareService|isForeground' | head -4"
pc add 100.100.1.1 | tee added; grep -q Added added || die "computer can't add the phone"
NAME=$(pc devices | tee /dev/stderr | awk '{print $1}')
ph() { pc "$1 100.100.1.1 $2"; }
ph ls ""; ph ls "/storage/emulated/0"
ph get "'/storage/emulated/0/Documents/phone file.txt'"; ph get /storage/emulated/0/Download/big.bin
adb pull "$T/phone file.txt" b.txt >/dev/null && cmp b.txt phone.txt || die "phone file differs"
adb pull $T/big.bin b.bin >/dev/null && cmp b.bin big.bin || die "phone big file differs"
ph ls /data/local/tmp 2>&1 | tee out; ph ls "/storage/emulated/0/../../../data" 2>&1 | tee -a out
grep -qv "isn't shared" out && die "a folder outside the phone's storage was served"
echo "phone -> computer OK"

step "screen off, app closed"
adb shell input keyevent 3; adb shell input keyevent 26; sleep 5
pc devices | grep online || die "stopped with the screen off"
adb shell input keyevent 26; adb shell input keyevent 82; sleep 2

step "looks"
adb shell cmd uimode night yes; sleep 2
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 5; shot night-devices
tap exact "Device key"; shot key; tap exact Close; check "key dialog"
tap contains "Share this phone"; sleep 3; shot off
pc devices | grep offline || die "still reachable after switching off"
check "end"
echo "=== all good"
