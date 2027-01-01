#!/usr/bin/env bash
set -euo pipefail

JAR_DIR="${JAR_DIR:-dist}"
BASE_URL="${BASE_URL:-http://127.0.0.1:8081}"
INTERNAL_TOKEN="${SHORT_LINK_INTERNAL_TOKEN:-dev-internal-token-change-me}"
APP_LOG="${APP_LOG:-app.log}"
CURL_CONNECT_TIMEOUT="${CURL_CONNECT_TIMEOUT:-5}"
CURL_MAX_TIME="${CURL_MAX_TIME:-10}"
STARTUP_TIMEOUT_SECONDS="${STARTUP_TIMEOUT_SECONDS:-60}"

curl_with_timeout() {
  curl --connect-timeout "${CURL_CONNECT_TIMEOUT}" --max-time "${CURL_MAX_TIME}" "$@"
}

extract_status_code() {
  printf '%s\n' "$1" | head -n 1 | awk '{print $2}'
}

extract_header() {
  local response="$1"
  local header_name="$2"
  printf '%s\n' "${response}" | awk -v h="${header_name}:" 'tolower($0) ~ ("^" tolower(h)) {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}'
}

extract_body() {
  printf '%s\n' "$1" | awk 'found {print} /^$/ {found=1}'
}

mapfile -t JAR_FILES < <(find "${JAR_DIR}" -type f -name '*.jar' ! -name '*.original' | sort)
if [ "${#JAR_FILES[@]}" -ne 1 ] || [ ! -f "${JAR_FILES[0]}" ]; then
  echo "Expected exactly one executable JAR in ${JAR_DIR}/, found:"
  ls -laR "${JAR_DIR}/" || true
  exit 1
fi
JAR_PATH="${JAR_FILES[0]}"
echo "Starting short-link-service JAR: ${JAR_PATH}"

APP_PID=""
cleanup() {
  local exit_code=$?
  if [ -n "${APP_PID}" ] && kill -0 "${APP_PID}" 2>/dev/null; then
    echo "Stopping application (PID ${APP_PID})..."
    kill "${APP_PID}" 2>/dev/null || true
    wait "${APP_PID}" 2>/dev/null || true
  fi
  if [ "${exit_code}" -ne 0 ] && [ -f "${APP_LOG}" ]; then
    echo "===== Application Logs (failure) ====="
    cat "${APP_LOG}"
  fi
}
trap cleanup EXIT

java -jar "${JAR_PATH}" > "${APP_LOG}" 2>&1 &
APP_PID=$!

HEALTH_URL="${BASE_URL}/actuator/health"
HEALTH_JSON=""
READY=false
for _ in $(seq 1 "${STARTUP_TIMEOUT_SECONDS}"); do
  if ! kill -0 "${APP_PID}" 2>/dev/null; then
    echo "Application process exited prematurely!"
    exit 1
  fi
  if HEALTH_JSON=$(curl_with_timeout -fsS "${HEALTH_URL}" 2>/dev/null); then
    STATUS=$(printf '%s' "${HEALTH_JSON}" | jq -r '.status // empty')
    if [ "${STATUS}" = "UP" ]; then
      READY=true
      break
    fi
  fi
  sleep 1
done

if [ "${READY}" != "true" ]; then
  echo "Timed out waiting for ${HEALTH_URL} to become UP."
  curl_with_timeout -sS "${HEALTH_URL}" || true
  exit 1
fi

echo "Health response: ${HEALTH_JSON}"
printf '%s' "${HEALTH_JSON}" | jq -e '.status == "UP" and .components.db.status == "UP" and .components.redis.status == "UP"' > /dev/null
curl_with_timeout -fsS "${BASE_URL}/actuator/health/liveness" | jq -e '.status == "UP"' > /dev/null
curl_with_timeout -fsS "${BASE_URL}/actuator/health/readiness" | jq -e '.status == "UP"' > /dev/null

API_DOCS_BODY=$(curl_with_timeout -fsS "${BASE_URL}/v3/api-docs")
printf '%s' "${API_DOCS_BODY}" | jq -e '.openapi != null and .info.title == "Short Link Service API"' > /dev/null
echo "Actuator health/probes and OpenAPI verified."

# 1. Verify /internal/v1/links rejects missing and wrong X-Internal-Token (401 INTERNAL_AUTH_FAILED)
NO_TOKEN_RESP=$(curl_with_timeout -sS -i "${BASE_URL}/internal/v1/links/AbCd1234" | tr -d '\r')
test "$(extract_status_code "${NO_TOKEN_RESP}")" = "401"
printf '%s' "$(extract_body "${NO_TOKEN_RESP}")" | jq -e '.code == "INTERNAL_AUTH_FAILED"' > /dev/null

WRONG_TOKEN_RESP=$(curl_with_timeout -sS -i \
  -H "X-Internal-Token: wrong-secret" \
  -H "Content-Type: application/json" \
  -X POST "${BASE_URL}/internal/v1/links" \
  -d '{}' | tr -d '\r')
test "$(extract_status_code "${WRONG_TOKEN_RESP}")" = "401"
printf '%s' "$(extract_body "${WRONG_TOKEN_RESP}")" | jq -e '.code == "INTERNAL_AUTH_FAILED"' > /dev/null
echo "[1/10] Internal token auth rejection verified (401 INTERNAL_AUTH_FAILED)."

# 2. Idempotent POST /internal/v1/links
TARGET_V1="https://example.com/smoke-v1?utm_source=douyin"
CREATE_PAYLOAD="{\"requestId\":\"smoke-req-1\",\"appId\":\"default\",\"bizType\":\"MARKETING\",\"bizId\":\"camp-smoke-1\",\"targetUrl\":\"${TARGET_V1}\"}"

CREATE_1_RESP=$(curl_with_timeout -sS -i \
  -H "X-Internal-Token: ${INTERNAL_TOKEN}" \
  -H "Content-Type: application/json" \
  -X POST "${BASE_URL}/internal/v1/links" \
  -d "${CREATE_PAYLOAD}" | tr -d '\r')
test "$(extract_status_code "${CREATE_1_RESP}")" = "201"
CREATE_1_BODY=$(extract_body "${CREATE_1_RESP}")
LINK_1_ID=$(printf '%s' "${CREATE_1_BODY}" | jq -er '.data.id | numbers')
SHORT_CODE_1=$(printf '%s' "${CREATE_1_BODY}" | jq -er '.data.shortCode | strings')

CREATE_2_RESP=$(curl_with_timeout -sS -i \
  -H "X-Internal-Token: ${INTERNAL_TOKEN}" \
  -H "Content-Type: application/json" \
  -X POST "${BASE_URL}/internal/v1/links" \
  -d "${CREATE_PAYLOAD}" | tr -d '\r')
test "$(extract_status_code "${CREATE_2_RESP}")" = "201"
CREATE_2_BODY=$(extract_body "${CREATE_2_RESP}")
printf '%s' "${CREATE_2_BODY}" | jq -e \
  --argjson id "${LINK_1_ID}" \
  --arg code "${SHORT_CODE_1}" \
  '.code == "OK" and .data.id == $id and .data.shortCode == $code' > /dev/null
echo "[2/10] Idempotent POST /internal/v1/links verified: id=${LINK_1_ID}, shortCode=${SHORT_CODE_1}."

# 3. GET /r/{shortCode} returns 302, matching Location, Cache-Control: no-store
for attempt in 1 2; do
  R_RESP=$(curl_with_timeout -sS -i \
    -H "User-Agent: Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) Mobile/15E148 MicroMessenger/8.0.49" \
    "${BASE_URL}/r/${SHORT_CODE_1}" | tr -d '\r')
  test "$(extract_status_code "${R_RESP}")" = "302"
  test "$(extract_header "${R_RESP}" "location")" = "${TARGET_V1}"
  printf '%s' "$(extract_header "${R_RESP}" "cache-control")" | grep -iq "no-store"
done
echo "[3/10] GET /r/${SHORT_CODE_1} 302 Found + Location + Cache-Control: no-store verified (miss & cache hit)."

# 4. Hot-update targetUrl immediately updates 302 Location and rejects unsafe URLs with 400
TARGET_V2="https://example.com/smoke-v2?updated=1"
HOT_UPDATE_RESP=$(curl_with_timeout -sS -i \
  -H "X-Internal-Token: ${INTERNAL_TOKEN}" \
  -H "Content-Type: application/json" \
  -X PUT "${BASE_URL}/internal/v1/links/${SHORT_CODE_1}/target-url" \
  -d "{\"targetUrl\":\"${TARGET_V2}\"}" | tr -d '\r')
test "$(extract_status_code "${HOT_UPDATE_RESP}")" = "200"
printf '%s' "$(extract_body "${HOT_UPDATE_RESP}")" | jq -e --arg url "${TARGET_V2}" '.data.targetUrl == $url' > /dev/null

R_V2_RESP=$(curl_with_timeout -sS -i \
  -H "User-Agent: curl/8.7.1" \
  "${BASE_URL}/r/${SHORT_CODE_1}" | tr -d '\r')
test "$(extract_status_code "${R_V2_RESP}")" = "302"
test "$(extract_header "${R_V2_RESP}" "location")" = "${TARGET_V2}"

for unsafe_url in "javascript:alert(1)" "http://127.0.0.1/admin"; do
  BAD_URL_RESP=$(curl_with_timeout -sS -i \
    -H "X-Internal-Token: ${INTERNAL_TOKEN}" \
    -H "Content-Type: application/json" \
    -X PUT "${BASE_URL}/internal/v1/links/${SHORT_CODE_1}/target-url" \
    -d "{\"targetUrl\":\"${unsafe_url}\"}" | tr -d '\r')
  test "$(extract_status_code "${BAD_URL_RESP}")" = "400"
  printf '%s' "$(extract_body "${BAD_URL_RESP}")" | jq -e '.code == "INVALID_REQUEST"' > /dev/null
done
echo "[4/10] Hot-update targetUrl + SSRF/XSS rejection verified."

# 5. Create link #2 under same (default, MARKETING, camp-smoke-1) and disable it -> 410 SHORT_LINK_DISABLED
TARGET_LINK_2="https://example.com/smoke-link-2"
CREATE_LINK2_RESP=$(curl_with_timeout -sS -i \
  -H "X-Internal-Token: ${INTERNAL_TOKEN}" \
  -H "Content-Type: application/json" \
  -X POST "${BASE_URL}/internal/v1/links" \
  -d "{\"requestId\":\"smoke-req-2\",\"appId\":\"default\",\"bizType\":\"MARKETING\",\"bizId\":\"camp-smoke-1\",\"targetUrl\":\"${TARGET_LINK_2}\"}" | tr -d '\r')
test "$(extract_status_code "${CREATE_LINK2_RESP}")" = "201"
SHORT_CODE_2=$(printf '%s' "$(extract_body "${CREATE_LINK2_RESP}")" | jq -er '.data.shortCode | strings')

DISABLE_RESP=$(curl_with_timeout -sS -i \
  -H "X-Internal-Token: ${INTERNAL_TOKEN}" \
  -H "Content-Type: application/json" \
  -X PATCH "${BASE_URL}/internal/v1/links/${SHORT_CODE_2}/status" \
  -d '{"status":"DISABLED"}' | tr -d '\r')
test "$(extract_status_code "${DISABLE_RESP}")" = "200"
printf '%s' "$(extract_body "${DISABLE_RESP}")" | jq -e '.data.status == "DISABLED" and .data.policyStatus == "NORMAL"' > /dev/null

DISABLED_R_RESP=$(curl_with_timeout -sS -i "${BASE_URL}/r/${SHORT_CODE_2}" | tr -d '\r')
test "$(extract_status_code "${DISABLED_R_RESP}")" = "410"
test -z "$(extract_header "${DISABLED_R_RESP}" "location")"
printf '%s' "$(extract_header "${DISABLED_R_RESP}" "cache-control")" | grep -iq "no-store"
printf '%s' "$(extract_body "${DISABLED_R_RESP}")" | jq -e '.code == "SHORT_LINK_DISABLED"' > /dev/null
echo "[5/10] Second link disabled verified (410 SHORT_LINK_DISABLED): shortCode=${SHORT_CODE_2}."

# 6. Batch block (syncVersion=1) -> both links return 410 SHORT_LINK_BLOCKED
BLOCK_RESP=$(curl_with_timeout -sS -i \
  -H "X-Internal-Token: ${INTERNAL_TOKEN}" \
  -H "Content-Type: application/json" \
  -X POST "${BASE_URL}/internal/v1/links/batch-sync" \
  -d '{"appId":"default","bizType":"MARKETING","bizId":"camp-smoke-1","syncVersion":1,"policyStatus":"BLOCKED","validFrom":null,"validUntil":null}' | tr -d '\r')
test "$(extract_status_code "${BLOCK_RESP}")" = "200"
printf '%s' "$(extract_body "${BLOCK_RESP}")" | jq -e '.data.applied == true and .data.affectedCount == 2' > /dev/null

for code in "${SHORT_CODE_1}" "${SHORT_CODE_2}"; do
  BLK_R_RESP=$(curl_with_timeout -sS -i "${BASE_URL}/r/${code}" | tr -d '\r')
  test "$(extract_status_code "${BLK_R_RESP}")" = "410"
  test -z "$(extract_header "${BLK_R_RESP}" "location")"
  printf '%s' "$(extract_header "${BLK_R_RESP}" "cache-control")" | grep -iq "no-store"
  printf '%s' "$(extract_body "${BLK_R_RESP}")" | jq -e '.code == "SHORT_LINK_BLOCKED"' > /dev/null
done
echo "[6/10] Batch policy BLOCKED verified on both links (410 SHORT_LINK_BLOCKED)."

# 7. Stale lower/equal syncVersion=1 is ignored (applied=false)
STALE_RESP=$(curl_with_timeout -sS -i \
  -H "X-Internal-Token: ${INTERNAL_TOKEN}" \
  -H "Content-Type: application/json" \
  -X POST "${BASE_URL}/internal/v1/links/batch-sync" \
  -d '{"appId":"default","bizType":"MARKETING","bizId":"camp-smoke-1","syncVersion":1,"policyStatus":"NORMAL","validFrom":null,"validUntil":null}' | tr -d '\r')
test "$(extract_status_code "${STALE_RESP}")" = "200"
printf '%s' "$(extract_body "${STALE_RESP}")" | jq -e '.data.applied == false and .data.affectedCount == 0' > /dev/null

STILL_BLK_RESP=$(curl_with_timeout -sS -i "${BASE_URL}/r/${SHORT_CODE_1}" | tr -d '\r')
test "$(extract_status_code "${STILL_BLK_RESP}")" = "410"
printf '%s' "$(extract_body "${STILL_BLK_RESP}")" | jq -e '.code == "SHORT_LINK_BLOCKED"' > /dev/null
echo "[7/10] Stale syncVersion replay ignored (applied=false)."

# 8. Batch unblock (syncVersion=2) -> link #1 returns 302, link #2 STILL returns 410 SHORT_LINK_DISABLED
UNBLOCK_RESP=$(curl_with_timeout -sS -i \
  -H "X-Internal-Token: ${INTERNAL_TOKEN}" \
  -H "Content-Type: application/json" \
  -X POST "${BASE_URL}/internal/v1/links/batch-sync" \
  -d '{"appId":"default","bizType":"MARKETING","bizId":"camp-smoke-1","syncVersion":2,"policyStatus":"NORMAL","validFrom":null,"validUntil":null}' | tr -d '\r')
test "$(extract_status_code "${UNBLOCK_RESP}")" = "200"
printf '%s' "$(extract_body "${UNBLOCK_RESP}")" | jq -e '.data.applied == true and .data.affectedCount == 2' > /dev/null

R1_AFTER_UNBLOCK=$(curl_with_timeout -sS -i "${BASE_URL}/r/${SHORT_CODE_1}" | tr -d '\r')
test "$(extract_status_code "${R1_AFTER_UNBLOCK}")" = "302"
test "$(extract_header "${R1_AFTER_UNBLOCK}" "location")" = "${TARGET_V2}"

R2_AFTER_UNBLOCK=$(curl_with_timeout -sS -i "${BASE_URL}/r/${SHORT_CODE_2}" | tr -d '\r')
test "$(extract_status_code "${R2_AFTER_UNBLOCK}")" = "410"
printf '%s' "$(extract_body "${R2_AFTER_UNBLOCK}")" | jq -e '.code == "SHORT_LINK_DISABLED"' > /dev/null
echo "[8/10] Batch unblock restored link #1 (302) while preserving link #2 DISABLED (410 SHORT_LINK_DISABLED)."

# 9. Unknown & malformed short codes return 404 SHORT_LINK_NOT_FOUND
MISSING_CODE="zz000001"
if [ "${SHORT_CODE_1}" = "${MISSING_CODE}" ] || [ "${SHORT_CODE_2}" = "${MISSING_CODE}" ]; then
  MISSING_CODE="zz000003"
fi
for code in "zzNonExist99" "${MISSING_CODE}"; do
  MISS_RESP=$(curl_with_timeout -sS -i "${BASE_URL}/r/${code}" | tr -d '\r')
  test "$(extract_status_code "${MISS_RESP}")" = "404"
  test -z "$(extract_header "${MISS_RESP}" "location")"
  printf '%s' "$(extract_body "${MISS_RESP}")" | jq -e '.code == "SHORT_LINK_NOT_FOUND"' > /dev/null
done
echo "[9/10] Malformed and unknown short codes verified (404 SHORT_LINK_NOT_FOUND)."

# 10. Verify RocketMQ click produce metrics, /actuator/health UP, /actuator/prometheus metrics, Bloom warmup, and clean graceful shutdown
PRODUCE_OK="0"
for _ in $(seq 1 30); do
  PRODUCE_OK_BODY=$(curl_with_timeout -fsS "${BASE_URL}/actuator/metrics/short_link.click_events.mq.produce?tag=result:success")
  PRODUCE_OK=$(printf '%s' "${PRODUCE_OK_BODY}" | jq -er '.measurements[] | select(.statistic == "COUNT") | .value')
  if awk -v ok="${PRODUCE_OK}" 'BEGIN { exit (ok > 0 ? 0 : 1) }'; then
    break
  fi
  sleep 0.5
done
PRODUCE_FAIL_BODY=$(curl_with_timeout -fsS "${BASE_URL}/actuator/metrics/short_link.click_events.mq.produce?tag=result:failed")
PRODUCE_FAIL=$(printf '%s' "${PRODUCE_FAIL_BODY}" | jq -er '.measurements[] | select(.statistic == "COUNT") | .value')
echo "RocketMQ click-events producer metrics: success=${PRODUCE_OK}, failed=${PRODUCE_FAIL}"
awk -v ok="${PRODUCE_OK}" 'BEGIN { exit (ok > 0 ? 0 : 1) }'
awk -v fail="${PRODUCE_FAIL}" 'BEGIN { exit (fail == 0 ? 0 : 1) }'

curl_with_timeout -fsS "${BASE_URL}/actuator/health" | jq -e '.status == "UP"' > /dev/null
PROM_BODY=$(curl_with_timeout -fsS "${BASE_URL}/actuator/prometheus")
printf '%s' "${PROM_BODY}" | grep -q "redirect_requests_total"
printf '%s' "${PROM_BODY}" | grep -q "short_link_click_events_"
printf '%s' "${PROM_BODY}" | grep -q "resilience4j_circuitbreaker_"
grep -q "Redis Bloom filter warmup completed" "${APP_LOG}"

echo "Initiating graceful shutdown (SIGTERM) for PID ${APP_PID}..."
kill -TERM "${APP_PID}"
set +e
wait "${APP_PID}"
STOP_RC=$?
set -e
APP_PID=""
echo "Graceful shutdown exit code: ${STOP_RC}"
if [ "${STOP_RC}" -ne 0 ] && [ "${STOP_RC}" -ne 143 ]; then
  echo "Unexpected shutdown exit code: ${STOP_RC}" >&2
  exit 1
fi

if grep -E "(^|[[:space:]])ERROR([[:space:]]|$)" "${APP_LOG}"; then
  echo "ERROR log entries detected during smoke run!" >&2
  exit 1
fi

echo "[10/10] Actuator health/prometheus, RocketMQ click publish, Bloom warmup, and clean graceful shutdown verified."
echo "short-link-service integration smoke test passed."
