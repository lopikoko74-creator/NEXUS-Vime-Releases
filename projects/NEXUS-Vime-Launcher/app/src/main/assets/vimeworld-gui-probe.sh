#!/bin/sh
set +e
echo NEXUS_VIME_OFFICIAL_ENTRYPOINT_BEGIN
echo '--- desktop launch metadata'
find /usr/share/applications /usr/local/share/applications -maxdepth 2 -type f -iname '*vime*.desktop' -print 2>/dev/null | head -n 6
for desktop in $(find /usr/share/applications /usr/local/share/applications -maxdepth 2 -type f -iname '*vime*.desktop' -print 2>/dev/null | head -n 3); do
    echo "--- $desktop"
    grep -E '^(Name|Exec|TryExec|Path|Icon|Terminal)=' "$desktop" 2>/dev/null
done
echo '--- official wrapper'
if [ -e /usr/bin/vimeworld ]; then
    ls -l /usr/bin/vimeworld
    readlink -f /usr/bin/vimeworld 2>/dev/null
    sed -n '1,160p' /usr/bin/vimeworld 2>/dev/null
else
    echo '/usr/bin/vimeworld missing'
fi
echo '--- package directory'
ls -lah /usr/lib/vimeworld 2>&1 | head -n 40
echo NEXUS_VIME_OFFICIAL_ENTRYPOINT_END

echo NEXUS_VIME_GUI_PROBE_BEGIN
echo '--- native ARM64 X11 window'
if command -v xmessage >/dev/null 2>&1; then
    DISPLAY=:0 xmessage -title NEXUS_X11_PROBE -timeout 2 'NEXUS X11 probe' >/tmp/nexus-x11-probe.log 2>&1 &
    X11_PID=$!
    sleep 1
    if DISPLAY=:0 xwininfo -root -tree 2>&1 | grep -q NEXUS_X11_PROBE; then
        echo NEXUS_X11_NATIVE_WINDOW_OK
    else
        echo NEXUS_X11_NATIVE_WINDOW_FAILED
        cat /tmp/nexus-x11-probe.log 2>/dev/null
    fi
    wait "$X11_PID" 2>/dev/null
else
    echo NEXUS_X11_PROBE_TOOL_MISSING
fi

echo '--- install isolated WebKitGTK test driver if needed'
if ! dpkg -s webkit2gtk-driver:amd64 2>/dev/null | grep -q '^Status: install ok installed'; then
    apt-get -o Acquire::ForceIPv4=true -o Acquire::Retries=2 -o Acquire::http::Timeout=25 -o Acquire::https::Timeout=25 update >/tmp/nexus-webkit-apt.log 2>&1
    apt-get -o Dpkg::Options::=--force-unsafe-io -y --no-install-recommends install webkit2gtk-driver:amd64 >>/tmp/nexus-webkit-apt.log 2>&1
fi
if ! test -x /usr/bin/WebKitWebDriver; then
    echo NEXUS_WEBKIT_DRIVER_PACKAGE_MISSING
    tail -n 20 /tmp/nexus-webkit-apt.log 2>/dev/null
else
    : > /tmp/nexus-webkit-driver.log
    BOX64_DYNAREC=1 /usr/local/bin/box64 /usr/bin/WebKitWebDriver --port=9515 >/tmp/nexus-webkit-driver.log 2>&1 &
    DRIVER_PID=$!
    READY=0
    for attempt in $(seq 1 20); do
        if python3 -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:9515/status', timeout=1).read()" >/dev/null 2>&1; then
            READY=1
            break
        fi
        if ! kill -0 "$DRIVER_PID" 2>/dev/null; then break; fi
        sleep 1
    done
    if [ "$READY" -eq 1 ]; then
        echo NEXUS_WEBKIT_DRIVER_READY
        if python3 - <<'PY' >/tmp/nexus-webkit-session.json 2>/tmp/nexus-webkit-request.err
import urllib.request
request = urllib.request.Request(
    "http://127.0.0.1:9515/session",
    data=b'{"capabilities":{}}',
    headers={"Content-Type": "application/json"},
    method="POST",
)
with urllib.request.urlopen(request, timeout=35) as response:
    print(response.read().decode("utf-8", "replace"))
PY
        then
            SESSION_ID=$(python3 -c "import json; d=json.load(open('/tmp/nexus-webkit-session.json')); print((d.get('value') or {}).get('sessionId') or d.get('sessionId') or '')" 2>/dev/null)
            if [ -n "$SESSION_ID" ]; then
                echo NEXUS_WEBKIT_SESSION_CREATED
                cat /tmp/nexus-webkit-session.json | cut -c1-650
                sleep 3
                TREE=$(DISPLAY=:0 xwininfo -root -tree -all 2>&1)
                printf '%s\n' "$TREE" | head -n 20
                if printf '%s\n' "$TREE" | awk '/^[[:space:]]*0x[0-9a-fA-F]+/ { if (match($0, /[0-9]+x[0-9]+[+-]/)) { g=substr($0,RSTART,RLENGTH); split(g,d,/x|[+-]/); if(d[1]>=300 && d[2]>=200) ok=1 } } END { exit !ok }'; then
                    echo NEXUS_WEBKIT_GUI_WINDOW_OK
                else
                    echo NEXUS_WEBKIT_GUI_WINDOW_MISSING
                fi
                python3 - "$SESSION_ID" <<'PY' >/dev/null 2>&1
import sys, urllib.request
request = urllib.request.Request("http://127.0.0.1:9515/session/" + sys.argv[1], method="DELETE")
urllib.request.urlopen(request, timeout=5).read()
PY
            else
                echo NEXUS_WEBKIT_SESSION_ID_MISSING
                cat /tmp/nexus-webkit-session.json | cut -c1-800
            fi
        else
            echo NEXUS_WEBKIT_SESSION_CREATE_FAILED
            tail -n 12 /tmp/nexus-webkit-request.err
            cat /tmp/nexus-webkit-session.json | cut -c1-800
        fi
    else
        echo NEXUS_WEBKIT_DRIVER_START_FAILED
    fi
    kill "$DRIVER_PID" 2>/dev/null
    wait "$DRIVER_PID" 2>/dev/null
    echo '--- WebKit driver log'
    tail -n 30 /tmp/nexus-webkit-driver.log
fi
echo NEXUS_VIME_GUI_PROBE_END
