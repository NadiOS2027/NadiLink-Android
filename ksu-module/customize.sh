#!/system/bin/sh
SKIPUNZIP=0

ui_print "- Installing Link to Nadi OS (System Companion)"
ui_print "- Systemizing into /system/priv-app/NadiLink/NadiLink.apk"
ui_print "- Applying privapp-permissions and power-save sysconfig exemptions"
ui_print "- Existing pairing keys and app state are preserved"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
