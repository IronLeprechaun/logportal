#!/bin/bash
# LogPortal automated emulator test suite
# Installs APK, grants permissions, tests HTTP API endpoints
# Requires: emulator running, adb available

PACKAGE="com.forgecast.logportal"
APK="$(dirname "$0")/../app/build/outputs/apk/debug/app-debug.apk"
PORT=9191
FORWARD_PORT=9191
PASS=0
FAIL=0
ERRORS=""

# Colors
GREEN='\033[0;32m'
RED='\033[0;31m'
YELLOW='\033[1;33m'
NC='\033[0m'

log() { echo -e "${YELLOW}[TEST]${NC} $1"; }
pass() { echo -e "${GREEN}  PASS${NC} $1"; PASS=$((PASS + 1)); }
fail() { echo -e "${RED}  FAIL${NC} $1 — $2"; FAIL=$((FAIL + 1)); ERRORS="$ERRORS\n  - $1: $2"; }

assert_json_field() {
    local json="$1" field="$2" expected="$3" label="$4"
    local actual
    actual=$(echo "$json" | python3 -c "import sys,json; print(json.load(sys.stdin).get('$field',''))" 2>/dev/null)
    if [ "$actual" = "$expected" ]; then
        pass "$label"
    else
        fail "$label" "expected '$expected', got '$actual'"
    fi
}

assert_json_field_exists() {
    local json="$1" field="$2" label="$3"
    local exists
    exists=$(echo "$json" | python3 -c "import sys,json; d=json.load(sys.stdin); print('yes' if '$field' in d else 'no')" 2>/dev/null)
    if [ "$exists" = "yes" ]; then
        pass "$label"
    else
        fail "$label" "field '$field' not found"
    fi
}

assert_json_gt() {
    local json="$1" field="$2" threshold="$3" label="$4"
    local actual
    actual=$(echo "$json" | python3 -c "import sys,json; print(json.load(sys.stdin).get('$field',0))" 2>/dev/null)
    if [ "$actual" -gt "$threshold" ] 2>/dev/null; then
        pass "$label ($actual > $threshold)"
    else
        fail "$label" "expected > $threshold, got '$actual'"
    fi
}

# ============ Setup ============

log "Checking emulator..."
if ! adb get-state >/dev/null 2>&1; then
    echo "No emulator/device found. Start one first."
    exit 1
fi

log "Installing LogPortal APK..."
adb install -r "$APK" 2>&1 | grep -E 'Success|Failure'

log "Granting READ_LOGS permission..."
adb shell pm grant "$PACKAGE" android.permission.READ_LOGS 2>&1

log "Force stopping any existing instance..."
adb shell am force-stop "$PACKAGE"
sleep 1

log "Starting LogPortal..."
adb shell am start -n "$PACKAGE/.MainActivity" 2>&1 | grep -E 'Starting|Error'

log "Setting up port forwarding (localhost:$FORWARD_PORT → device:$PORT)..."
adb forward tcp:$FORWARD_PORT tcp:$PORT > /dev/null 2>&1

log "Waiting for HTTP server to come up..."
for i in $(seq 1 15); do
    if curl -s --connect-timeout 1 http://localhost:$FORWARD_PORT/status > /dev/null 2>&1; then
        log "Server ready after ${i}s"
        break
    fi
    sleep 1
done

# ============ Test: Status endpoint ============

log "Testing GET /status..."
RESPONSE=$(curl -s http://localhost:$FORWARD_PORT/status)
assert_json_field "$RESPONSE" "active" "True" "status.active is true (auto-started)"
assert_json_field_exists "$RESPONSE" "buffered" "status has buffered field"
assert_json_field_exists "$RESPONSE" "filters" "status has filters field"
assert_json_field_exists "$RESPONSE" "uptime" "status has uptime field"

# ============ Test: Default filters (empty) ============

log "Testing GET /filters (default = empty)..."
RESPONSE=$(curl -s http://localhost:$FORWARD_PORT/filters)
TAGS=$(echo "$RESPONSE" | python3 -c "import sys,json; print(len(json.load(sys.stdin).get('tags',[])))" 2>/dev/null)
if [ "$TAGS" = "0" ]; then
    pass "default filters empty"
else
    fail "default filters empty" "got $TAGS tags"
fi

# ============ Test: Set filters ============

log "Testing POST /filters..."
RESPONSE=$(curl -s -X POST http://localhost:$FORWARD_PORT/filters \
    -H "Content-Type: application/json" \
    -d '{"tags": ["Kit", "Forgecast"]}')
assert_json_field "$RESPONSE" "success" "True" "set filters success"

# Verify filters were saved
RESPONSE=$(curl -s http://localhost:$FORWARD_PORT/filters)
TAGS=$(echo "$RESPONSE" | python3 -c "import sys,json; tags=json.load(sys.stdin).get('tags',[]); print(','.join(tags))" 2>/dev/null)
if [ "$TAGS" = "Kit,Forgecast" ]; then
    pass "filters persisted correctly"
else
    fail "filters persisted correctly" "got '$TAGS'"
fi

FILTER=$(echo "$RESPONSE" | python3 -c "import sys,json; print(json.load(sys.stdin).get('logcatFilter',''))" 2>/dev/null)
if [ "$FILTER" = "Kit:V Forgecast:V *:S" ]; then
    pass "logcat filter string correct"
else
    fail "logcat filter string correct" "got '$FILTER'"
fi

# ============ Test: Status reflects filters ============

log "Testing status includes filters..."
RESPONSE=$(curl -s http://localhost:$FORWARD_PORT/status)
FILTER_IN_STATUS=$(echo "$RESPONSE" | python3 -c "import sys,json; d=json.load(sys.stdin); print(len(d.get('filters',[])))" 2>/dev/null)
if [ "$FILTER_IN_STATUS" = "2" ]; then
    pass "status shows 2 configured filters"
else
    fail "status shows 2 configured filters" "got $FILTER_IN_STATUS"
fi

# ============ Test: Logs captured (give it time to capture some) ============

# Reset filters to capture everything so we get some logs
curl -s -X POST http://localhost:$FORWARD_PORT/filters \
    -H "Content-Type: application/json" \
    -d '{"tags": []}' > /dev/null

sleep 3

log "Testing GET /logs (should have captured some logs)..."
RESPONSE=$(curl -s "http://localhost:$FORWARD_PORT/logs?lines=50")
assert_json_field_exists "$RESPONSE" "lines" "logs response has lines"
assert_json_field_exists "$RESPONSE" "count" "logs response has count"
assert_json_field_exists "$RESPONSE" "totalBuffered" "logs response has totalBuffered"
assert_json_gt "$RESPONSE" "count" "0" "captured some logs"

# ============ Test: Log query with time filter ============

log "Testing GET /logs with since param..."
SINCE=$(($(date +%s) * 1000 - 60000))  # 1 minute ago
RESPONSE=$(curl -s "http://localhost:$FORWARD_PORT/logs?lines=50&since=$SINCE")
assert_json_gt "$RESPONSE" "count" "0" "logs since 1 min ago have entries"

# ============ Test: Log query with search filter ============

log "Testing GET /logs with search filter..."
RESPONSE=$(curl -s "http://localhost:$FORWARD_PORT/logs?lines=50&filter=android")
# May or may not have results — just verify the response shape
assert_json_field_exists "$RESPONSE" "lines" "filtered logs response valid"

# ============ Test: Stats endpoint ============

log "Testing GET /stats..."
RESPONSE=$(curl -s http://localhost:$FORWARD_PORT/stats)
assert_json_field_exists "$RESPONSE" "totalLogs" "stats has totalLogs"
assert_json_field_exists "$RESPONSE" "oldestTimestamp" "stats has oldestTimestamp"
assert_json_gt "$RESPONSE" "totalLogs" "0" "stats shows logs stored"

# ============ Test: Clear ============

log "Testing POST /clear..."
RESPONSE=$(curl -s -X POST http://localhost:$FORWARD_PORT/clear)
assert_json_field "$RESPONSE" "success" "True" "clear success"

# Verify cleared
RESPONSE=$(curl -s http://localhost:$FORWARD_PORT/stats)
TOTAL=$(echo "$RESPONSE" | python3 -c "import sys,json; print(json.load(sys.stdin).get('totalLogs',0))" 2>/dev/null)
if [ "$TOTAL" = "0" ]; then
    pass "logs cleared successfully"
else
    fail "logs cleared successfully" "still has $TOTAL logs"
fi

# ============ Test: Stop and start ============

log "Testing POST /stop..."
RESPONSE=$(curl -s -X POST http://localhost:$FORWARD_PORT/stop)
assert_json_field "$RESPONSE" "success" "True" "stop success"

RESPONSE=$(curl -s http://localhost:$FORWARD_PORT/status)
assert_json_field "$RESPONSE" "active" "False" "status shows stopped"

log "Testing POST /start with filter..."
RESPONSE=$(curl -s -X POST http://localhost:$FORWARD_PORT/start \
    -H "Content-Type: application/json" \
    -d '{"filter": "ActivityManager:V *:S", "clear": true}')
assert_json_field "$RESPONSE" "success" "True" "start with filter success"

RESPONSE=$(curl -s http://localhost:$FORWARD_PORT/status)
assert_json_field "$RESPONSE" "active" "True" "status shows running after start"

# ============ Test: Filter persistence across restart ============

log "Testing filter persistence across service restart..."
# Set filters
curl -s -X POST http://localhost:$FORWARD_PORT/filters \
    -H "Content-Type: application/json" \
    -d '{"tags": ["TestTag1", "TestTag2"]}' > /dev/null

# Let SharedPreferences.apply() flush to disk
sleep 2

# Force stop and restart
adb shell am force-stop "$PACKAGE"
sleep 2
adb shell am start -n "$PACKAGE/.MainActivity" 2>&1 | grep -E 'Starting|Error'
# Wait for server to come back
for i in $(seq 1 15); do
    if curl -s --connect-timeout 1 http://localhost:$FORWARD_PORT/status > /dev/null 2>&1; then
        break
    fi
    sleep 1
done

RESPONSE=$(curl -s http://localhost:$FORWARD_PORT/filters)
TAGS=$(echo "$RESPONSE" | python3 -c "import sys,json; tags=json.load(sys.stdin).get('tags',[]); print(','.join(tags))" 2>/dev/null)
if [ "$TAGS" = "TestTag1,TestTag2" ]; then
    pass "filters survived app restart"
else
    fail "filters survived app restart" "got '$TAGS'"
fi

# ============ Cleanup ============

log "Cleaning up port forward..."
adb forward --remove tcp:$FORWARD_PORT 2>/dev/null || true

# ============ Results ============

echo ""
echo "================================"
echo -e "Results: ${GREEN}$PASS passed${NC}, ${RED}$FAIL failed${NC}"
if [ $FAIL -gt 0 ]; then
    echo -e "\nFailures:${ERRORS}"
fi
echo "================================"

exit $FAIL
