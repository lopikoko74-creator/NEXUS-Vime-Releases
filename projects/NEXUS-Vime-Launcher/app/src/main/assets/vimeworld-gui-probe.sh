#!/bin/sh
set +e
echo NEXUS_VIME_GUI_PROBE_BEGIN
echo '--- native ARM64 X11 connectivity only (not a VimeWorld readiness test)'
if command -v xmessage >/dev/null 2>&1; then
    DISPLAY=:0 xmessage -title NEXUS_X11_PROBE -timeout 2 'NEXUS X11 probe' >/tmp/nexus-x11-probe.log 2>&1 &
    X11_PID=$!
    sleep 1
    if DISPLAY=:0 xwininfo -root -tree 2>&1 | grep -q NEXUS_X11_PROBE; then
        echo NEXUS_X11_NATIVE_WINDOW_OK
    else
        echo NEXUS_X11_NATIVE_WINDOW_FAILED
        tail -n 8 /tmp/nexus-x11-probe.log 2>/dev/null
    fi
    wait "$X11_PID" 2>/dev/null
else
    echo NEXUS_X11_PROBE_TOOL_MISSING
    echo 'Skipping optional xmessage probe; Xvfb socket is checked separately.'
fi
echo '--- WebKitWebDriver test intentionally disabled'
echo 'The standalone WebKit test is not evidence that VimeWorld itself created a window.'
echo NEXUS_VIME_GUI_PROBE_END
