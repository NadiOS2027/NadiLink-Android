#!/system/bin/sh
PIDFILE="/dev/nadi_link_watchdog.pid"

if [ -f "$PIDFILE" ]; then
  OLD_PID="$(cat "$PIDFILE" 2>/dev/null)"
  if [ -n "$OLD_PID" ]; then
    kill "$OLD_PID" >/dev/null 2>&1 || true
  fi
  rm -f "$PIDFILE"
fi
