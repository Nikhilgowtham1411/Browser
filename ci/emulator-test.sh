#!/bin/bash
# Runs the APK on an emulator: ads page, video page, big file download. Saves screenshots + log.
set -x
PKG=com.nikhil.stealthbrowser
ACT=$PKG/com.nikhil.browser.MainActivity
mkdir -p out
adb install -r StealthBrowser.apk
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null
adb shell mkdir -p /sdcard/Android/data/$PKG/files
adb shell touch /sdcard/Android/data/$PKG/files/nosecure
adb logcat -c
open_url() { adb shell am start -n $ACT -a android.intent.action.VIEW -d "'$1'"; }

adb shell am start -n $ACT
sleep 20                                   # let filter lists load
adb exec-out screencap -p > out/0_home.png

open_url "https://timesofindia.indiatimes.com/"
sleep 30
adb exec-out screencap -p > out/1_ads_news.png

open_url "https://www.speedtest.net/"
sleep 20
adb exec-out screencap -p > out/2_ads_speedtest.png

open_url "https://hlsjs.video-dev.org/demo/"
sleep 25
adb exec-out screencap -p > out/3_video.png

open_url "https://cdn.kernel.org/pub/linux/kernel/v6.x/linux-6.12.tar.xz"
sleep 45
adb exec-out screencap -p > out/4_download.png
adb shell cmd statusbar expand-notifications; sleep 2
adb exec-out screencap -p > out/5_notification.png
adb shell cmd statusbar collapse
sleep 20
adb shell ls -la /sdcard/Download/Stealth/ > out/files.txt 2>&1
adb logcat -d > out/logcat_full.txt
grep -iE "Stealth|AndroidRuntime|FATAL|hetzner|DownloadService|ForegroundService" out/logcat_full.txt | grep -v "media found" > out/log.txt
tail -n 120 out/log.txt
cat out/files.txt
exit 0
