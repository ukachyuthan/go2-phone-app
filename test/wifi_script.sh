#!/bin/bash
# Runs app/assets/robot_wifi.sh against stand-in commands in a temporary folder. Touches no real network. All cases in parallel.
S=$(cd "$(dirname "$0")/.." && pwd)/app/assets/robot_wifi.sh; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
one() {  # name, HOME works 1/0, hotspot works 1/0, phone confirms 1/0, service running 1/0, command, expected end state, expected reply
  R=$T/$1; B=$R/bin; mkdir -p $B $R/{run,var/log,sys/class/net/wlan1,unitree/etc/wifi} $R/unitree/module/network_manager/upper_bluetooth/{ap_connect,wpa_connect}
  echo ca:fe:0f:f7:f2:bf > $R/sys/class/net/wlan1/address; echo 'correcthorsebattery' > $R/run/go2-wifi.pw; printf "HOME_SSID='My Home'\nHOME_PASS='a b\$c12345'\n" > $R/unitree/etc/wifi/arbiter.conf
  [ "$6" = home ] && echo AP > $R/state || echo STA > $R/state
  cat > $R/unitree/module/network_manager/upper_bluetooth/ap_connect/ap_connect.sh <<X
[[ -n "\${BASH_SOURCE[0]}" ]] || exit 2
echo "ap \$*" >> $R/calls
if [[ "\$*" == *-S* ]]; then echo none > $R/state; exit 42; fi
[ $3 = 1 ] && { echo AP > $R/state; exit 0; }; exit 30
X
  cat > $R/unitree/module/network_manager/upper_bluetooth/wpa_connect/wpa_connect.sh <<X
echo "sta \$*" >> $R/calls; [ $2 = 1 ] && echo STA > $R/state; exit 0
X
  printf '#!/bin/bash\ncase "$*" in *go2-wifi*) exit 3;; *test*) exit 3;; *) exit %s;; esac\n' $((1 - $5)) > $B/systemctl
  printf '#!/bin/bash\nwhile [[ $1 == -* ]]; do [ $1 = -p ] && shift; shift; done\nsetsid "$@" >%s/bg 2>&1 & echo $! > %s/bgpid\n' $R $R > $B/systemd-run
  printf '#!/bin/bash\ngrep -q AP %s/state\n' $R > $B/pgrep; printf '#!/bin/bash\n[ "$2" = "wpa_supplicant.*wlan0" ] && echo none > %s/state; exit 0\n' $R > $B/pkill
  printf '#!/bin/bash\n[[ "$*" == *show* ]] && grep -q STA %s/state && echo "    inet 10.0.0.2/8"; exit 0\n' $R > $B/ip; chmod +x $B/*
  out=$(PATH=$B:$PATH GO2_ROOT=$R GO2_CONFIRM=4 GO2_IPWAIT=1 GO2_PAUSE=0.2 bash $S $6)
  [ "$4" = 1 ] && { sleep 2.5; touch $R/run/go2-wifi.ok; }
  for i in $(seq 40); do sleep .5; [ -f $R/bgpid ] && kill -0 $(cat $R/bgpid) 2>/dev/null || break; done
  st=$(cat $R/state); h=$([ -e $R/unitree/etc/wifi/arbiter.hold ] && echo paused || echo running); pw=$([ "$8" = ok ] && [ -e $R/run/go2-wifi.pw ] && [ $6 = travel ] && echo LEFT)
  if [ "$st $h" = "$7" ] && [[ "$out" == $8* ]] && [ -z "$pw" ]; then echo "PASS $1: $st, automatic switcher $h, reply '$out'"; else echo "FAIL $1: got '$st $h' reply '$out' $pw"; cat $R/calls $R/bg $R/var/log/go2-wifi.log; fi
}
{ one confirmed 1 1 1 0 travel "AP paused" ok & one nobody_came 1 1 0 0 travel "STA running" ok & one hotspot_broken 1 0 0 0 travel "STA running" ok &
  one service_on 1 1 1 1 travel "AP paused" ok & one go_home 1 1 0 0 home "STA running" ok & one home_out_of_reach 0 1 0 0 home "AP paused" ok &
  one nobody_and_no_home 0 1 0 0 travel "AP paused" ok & wait; } | tee $T/res
# the real systemd, with the script's own options: what the script starts must outlive it (it did not on 2026-12-29: the hotspot died with it)
o=$(grep -o -- 'systemd-run .* --setenv' $S | sed 's/^systemd-run//; s/--setenv//; s/go2-wifi/go2-wifi-test/')
live() { m=5432$RANDOM; systemd-run --user $1 bash -c "setsid sleep $m & sleep 1"; sleep 3; pkill -f "^sleep $m"; }
live "$o" && echo "PASS survives: Wi-Fi programs outlive the script" >> $T/res || echo "FAIL survives" >> $T/res
live "${o/-p KillMode=process/}" && echo "FAIL old_fault: this test cannot see the fault" >> $T/res || echo "PASS old_fault: without the option they are killed" >> $T/res
tail -2 $T/res
grep -h "ap -i\|sta" $T/confirmed/calls $T/go_home/calls
[ $(grep -c ^PASS $T/res) = 9 ] && echo "ALL PASS" || { echo FAILED; exit 1; }
