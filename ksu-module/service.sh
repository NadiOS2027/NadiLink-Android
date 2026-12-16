#!/system/bin/sh
MODDIR=${0%/*}
PKG="org.nadios.link"
SVC="org.nadios.link/.core.LinkForegroundService"
PIDFILE="/dev/nadi_link_watchdog.pid"
FLAG_FILE="/data/data/org.nadios.link/files/service_enabled.flag"

if [ -f "$PIDFILE" ]; then
  OLD_PID="$(cat "$PIDFILE" 2>/dev/null)"
  if [ -n "$OLD_PID" ] && [ "$OLD_PID" != "$$" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    exit 0
  fi
fi
echo "$$" > "$PIDFILE"

while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
done
while [ ! -d /sdcard/Android ]; do
  sleep 2
done
sleep 3

apply_exemptions() {
  dumpsys deviceidle whitelist +"$PKG" >/dev/null 2>&1 || true
  cmd appops set "$PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
  cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
  cmd appops set "$PKG" SYSTEM_EXEMPT_FROM_HIBERNATION allow >/dev/null 2>&1 || true
  cmd appops set "$PKG" SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS allow >/dev/null 2>&1 || true
  cmd appops set "$PKG" START_FOREGROUND allow >/dev/null 2>&1 || true
  am set-standby-bucket "$PKG" active >/dev/null 2>&1 || true
}

unfreeze_if_needed() {
  pid="$1"
  uid="$(stat -c '%u' "/proc/$pid" 2>/dev/null)"
  [ -z "$uid" ] && return 0
  for f in /sys/fs/cgroup/apps/uid_"$uid"/pid_*/cgroup.freeze; do
    [ -f "$f" ] || continue
    state="$(cat "$f" 2>/dev/null)"
    if [ "$state" = "1" ]; then
      apply_exemptions
      echo 0 > "$f" 2>/dev/null || true
    fi
  done
}

is_fgs_running() {
  dumpsys activity services "$SVC" 2>/dev/null | grep -q "isForeground=true"
}

apply_exemptions

tick=0
backoff=20

while true; do
  if ! pm path "$PKG" >/dev/null 2>&1; then
    sleep 30
    continue
  fi

  if [ -f "$FLAG_FILE" ] && [ "$(cat "$FLAG_FILE" 2>/dev/null | tr -d ' \t\r\n')" = "0" ]; then
    sleep 20
    tick=$((tick + 1))
    continue
  fi

  if [ $((tick % 45)) -eq 0 ]; then
    apply_exemptions
  fi

  PIDS="$(pidof "$PKG" 2>/dev/null)"
  if [ -n "$PIDS" ]; then
    for p in $PIDS; do
      unfreeze_if_needed "$p"
    done
    if is_fgs_running; then
      backoff=20
      tick=$((tick + 1))
      sleep 20
      continue
    fi
  fi

  apply_exemptions
  am start-foreground-service -n "$SVC" >/dev/null 2>&1 || am startservice -n "$SVC" >/dev/null 2>&1 || true
  sleep 3

  if is_fgs_running; then
    backoff=20
    tick=$((tick + 1))
    sleep 20
  else
    tick=$((tick + 1))
    sleep "$backoff"
    next_backoff=$((backoff * 2))
    if [ "$next_backoff" -gt 120 ]; then
      backoff=120
    else
      backoff="$next_backoff"
    fi
  fi
done
