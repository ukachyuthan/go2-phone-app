#!/bin/bash
# Go2 Remote: switches the robot between home Wi-Fi and its own hotspot. The app copies this to the robot and runs it over SSH.
#   robot_wifi.sh travel   reads the hotspot password from /run/go2-wifi.pw, prints "ok <hotspot name> <its address>"
#   robot_wifi.sh home
# The reply comes before the switch (the switch cuts the connection). Never leaves the robot without Wi-Fi:
#   hotspot on, but no phone confirms (touch /run/go2-wifi.ok) within CONFIRM s -> home again;   home not reachable -> hotspot again.
# It uses the robot's own scripts with bash: the automatic switcher starts them with sh, where they fail. That switcher is paused
# (arbiter.hold) while the hotspot is on: its scan every 20 s would disturb the link, and it could switch in the middle of a walk.
set -u
R=${GO2_ROOT:-}; CONFIRM=${GO2_CONFIRM:-180}; IPWAIT=${GO2_IPWAIT:-40}; PAUSE=${GO2_PAUSE:-3}
NM=$R/unitree/module/network_manager/upper_bluetooth
AP=$NM/ap_connect/ap_connect.sh; STA=$NM/wpa_connect/wpa_connect.sh
W=$R/unitree/etc/wifi; HOLD=$W/arbiter.hold; PW=$R/run/go2-wifi.pw; OK=$R/run/go2-wifi.ok; LOG=$R/var/log/go2-wifi.log
log() { echo "$(date '+%F %T') $*" >> "$LOG"; }
no() { echo "$*"; exit 1; }
name() { m=$(cat "$R/sys/class/net/wlan1/address") || return 1; m=${m//:/}; m=${m^^}; echo "Go2-${m: -4}"; }
has_ip() { ip -4 addr show wlan0 2>/dev/null | grep -q "inet "; }

hotspot() {  # $1 = password, or nothing: the hotspot of last time
    if [ -n "${1:-}" ]; then a=(-i wlan1 -s "$(name)" -p "$1" -b 5 -c 149); else a=(-r); fi
    pkill -f 'wpa_supplicant.*wlan0'; pkill -f 'dhclient.*wlan0'; sleep 1; ip addr flush dev wlan0
    for n in 1 2 3; do
        timeout 40 bash "$AP" "${a[@]}" >/dev/null 2>&1
        rc=$?; pgrep -x hostapd >/dev/null && { log "hotspot on"; return 0; }
        log "hotspot did not start (try $n, code $rc)"; sleep "$PAUSE"
    done
    return 1
}

home() {
    timeout 40 bash "$AP" -i wlan1 -S >/dev/null 2>&1
    HOME_SSID=; HOME_PASS=; [ -f "$W/arbiter.conf" ] && . "$W/arbiter.conf"
    for n in 1 2 3; do
        if [ -z "$HOME_SSID" ]; then timeout 60 bash "$STA" -i wlan0 -r >/dev/null 2>&1
        elif [ -n "$HOME_PASS" ]; then timeout 60 bash "$STA" -i wlan0 -s "$HOME_SSID" -p "$HOME_PASS" >/dev/null 2>&1
        else timeout 60 bash "$STA" -i wlan0 -s "$HOME_SSID" >/dev/null 2>&1; fi
        for ((i = 0; i < IPWAIT; i++)); do has_ip && { rm -f "$HOLD"; log "home Wi-Fi on"; return 0; }; sleep 1; done
        log "no home Wi-Fi (try $n)"
    done
    return 1
}

go() {  # in the background, after the reply is out. KillMode=process: otherwise systemd ends hostapd / wpa_supplicant together with this script
    systemd-run --quiet --collect --unit=go2-wifi -p KillMode=process --setenv=GO2_ROOT="$R" bash "$0" "$1" || no "it is already switching: wait a minute"
}

case "${1:-}" in
travel|home)
    # our walking service may keep running: it does not use Wi-Fi itself, and without a link the robot only stays where it is
    [ -f "$AP" ] && [ -f "$STA" ] || no "this robot has no hotspot scripts"
    systemctl is-active --quiet go2-wifi && no "it is already switching: wait a minute"
    if [ "$1" = travel ]; then
        n=$(name) || no "the robot's hotspot radio is missing"
        p=$(cat "$PW" 2>/dev/null); [ ${#p} -ge 12 ] || no "no hotspot password arrived"
        rm -f "$OK"
    fi
    go "_$1"
    if [ "$1" = travel ]; then echo "ok $n $(cat "$R/sys/class/net/wlan1/address")"; else echo ok; fi ;;
_travel)
    p=$(cat "$PW"); rm -f "$PW"; sleep "$PAUSE"; log "asked for the hotspot"; touch "$HOLD"; sleep "$PAUSE"
    if hotspot "$p"; then
        for ((i = 0; i < CONFIRM; i++)); do [ -e "$OK" ] && { rm -f "$OK"; log "a phone is on it"; exit 0; }; sleep 1; done
        log "no phone came"
    fi
    home || hotspot "$p" || rm -f "$HOLD" ;;
_home)
    sleep "$PAUSE"; log "asked for home Wi-Fi"; touch "$HOLD"
    home || hotspot || rm -f "$HOLD" ;;
*) no "usage: travel | home" ;;
esac
