#!/system/bin/sh
# Loads nms_ttl.ko once the phone has booted. The module does nothing until NetModeSwitch sets ttl/hl.
MODDIR=${0%/*}
LOG=$MODDIR/load.log
RELEASE=$(cat "$MODDIR/release" 2>/dev/null)

# A different kernel (an OTA) would reject or, worse, misread the module: do not try.
if [ -n "$RELEASE" ] && [ "$(uname -r)" != "$RELEASE" ]; then
  echo "$(date) kernel $(uname -r) != $RELEASE, not loaded" > "$LOG"
  exit 0
fi
# A load that did not finish (the phone rebooted during it) leaves this marker: stop trying.
if [ -f "$MODDIR/loading" ]; then
  echo "$(date) previous load did not finish, module disabled" > "$LOG"
  rm -f "$MODDIR/loading"
  touch "$MODDIR/disable"
  exit 0
fi
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done
sleep 15
grep -q '^nms_ttl ' /proc/modules && exit 0
touch "$MODDIR/loading"; sync
insmod "$MODDIR/nms_ttl.ko" > "$LOG" 2>&1
echo "$(date) insmod rc=$?" >> "$LOG"
rm -f "$MODDIR/loading"
