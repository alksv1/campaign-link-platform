#!/usr/bin/env bash
set -euo pipefail

JAR_DIR="${JAR_DIR:-dist}"
BASE_URL="${BASE_URL:-http://127.0.0.1:8080}"
APP_LOG="${APP_LOG:-app.log}"
CURL_CONNECT_TIMEOUT="${CURL_CONNECT_TIMEOUT:-5}"
CURL_MAX_TIME="${CURL_MAX_TIME:-10}"
STARTUP_TIMEOUT_SECONDS="${STARTUP_TIMEOUT_SECONDS:-60}"

curl_with_timeout() {
  curl --connect-timeout "${CURL_CONNECT_TIMEOUT}" --max-time "${CURL_MAX_TIME}" "$@"
}

wait_for_campaign_stats() {
  local campaign_id="$1"
  local expected_clicks="$2"
  local expected_channel="$3"
  local max_attempts="${4:-20}"
  local interval_seconds="${5:-0.5}"
  local stats_body=""

  for _ in $(seq 1 "${max_attempts}"); do
    stats_body=$(curl_with_timeout -fsS "${BASE_URL}/api/campaigns/${campaign_id}/stats")
    if printf '%s' "${stats_body}" | jq -e \
      --argjson id "${campaign_id}" \
      --argjson expected "${expected_clicks}" \
      --arg ch "${expected_channel}" \
      '.campaignId == $id and .totalClicks == $expected and (.channelStats | length == 1) and .channelStats[0].channel == $ch and .channelStats[0].clicks == $expected' > /dev/null; then
      echo "GET /api/campaigns/${campaign_id}/stats response: ${stats_body}"
      return 0
    fi
    sleep "${interval_seconds}"
  done

  echo "Timed out waiting for campaign ${campaign_id} stats to reach totalClicks=${expected_clicks}. Last response: ${stats_body}"
  return 1
}

wait_for_hotkey_sample() {
  local expected_code="$1"
  local min_count="${2:-1}"
  local max_attempts="${3:-15}"
  local interval_seconds="${4:-0.2}"
  local hotkeys_body=""

  for _ in $(seq 1 "${max_attempts}"); do
    hotkeys_body=$(curl_with_timeout -fsS "${BASE_URL}/api/hotkeys?limit=5")
    if printf '%s' "${hotkeys_body}" | jq -e \
      --arg code "${expected_code}" \
      --argjson min "${min_count}" \
      '.enabled == true and (.hotkeys | type == "array") and any(.hotkeys[]; .shortCode == $code and .estimatedCount >= $min)' > /dev/null; then
      echo "GET /api/hotkeys?limit=5 response: ${hotkeys_body}"
      return 0
    fi
    sleep "${interval_seconds}"
  done

  echo "Timed out waiting for GET /api/hotkeys?limit=5 to include shortCode=${expected_code} with estimatedCount>=${min_count}. Last response: ${hotkeys_body}"
  return 1
}

JAR_FILES=("${JAR_DIR}"/*.jar)
if [ "${#JAR_FILES[@]}" -ne 1 ] || [ ! -f "${JAR_FILES[0]}" ]; then
  echo "Expected exactly one JAR in ${JAR_DIR}/, found:"
  ls -la "${JAR_DIR}/" || true
  exit 1
fi
JAR_PATH="${JAR_FILES[0]}"
echo "Starting application JAR: ${JAR_PATH}"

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

export MANAGEMENT_HEALTH_SHOW_DETAILS="${MANAGEMENT_HEALTH_SHOW_DETAILS:-always}"
if [ "${STATS_ROCKETMQ_ENABLED:-false}" = "true" ] && [ -z "${MANAGEMENT_ENDPOINTS_INCLUDE:-}" ]; then
  export MANAGEMENT_ENDPOINTS_INCLUDE="health,metrics"
fi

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
printf '%s' "${HEALTH_JSON}" | jq -e '.status == "UP"' > /dev/null
printf '%s' "${HEALTH_JSON}" | jq -e '.components.db.status == "UP"' > /dev/null
printf '%s' "${HEALTH_JSON}" | jq -e '.components.redis.status == "UP"' > /dev/null

echo "Flyway migration log lines:"
grep -E "Flyway|DbMigrate" "${APP_LOG}" || true

API_DOCS_BODY=$(curl_with_timeout -fsS "${BASE_URL}/v3/api-docs")
printf '%s' "${API_DOCS_BODY}" | jq -e '.openapi != null and .info.title == "CampaignLink Platform API"' > /dev/null
echo "GET /v3/api-docs verified."

CREATE_BODY=$(curl_with_timeout -fsS -X POST "${BASE_URL}/api/campaigns" \
  -H "Content-Type: application/json" \
  -d '{"name":"CI Smoke Campaign"}')
echo "POST /api/campaigns response: ${CREATE_BODY}"
CREATED_ID=$(printf '%s' "${CREATE_BODY}" | jq -er '.id | numbers')
printf '%s' "${CREATE_BODY}" | jq -e '.name == "CI Smoke Campaign" and .status == "DRAFT"' > /dev/null

ACTIVATE_CAMPAIGN_BODY=$(curl_with_timeout -fsS -X PUT "${BASE_URL}/api/campaigns/${CREATED_ID}" \
  -H "Content-Type: application/json" \
  -d '{"name":"CI Smoke Campaign","status":"ACTIVE"}')
echo "PUT /api/campaigns/${CREATED_ID} response: ${ACTIVATE_CAMPAIGN_BODY}"
printf '%s' "${ACTIVATE_CAMPAIGN_BODY}" | jq -e --argjson id "${CREATED_ID}" '.id == $id and .status == "ACTIVE"' > /dev/null

LIST_BODY=$(curl_with_timeout -fsS "${BASE_URL}/api/campaigns")
echo "GET /api/campaigns response: ${LIST_BODY}"
printf '%s' "${LIST_BODY}" | jq -e --argjson id "${CREATED_ID}" \
  '.page == 1 and .size == 20 and .total >= 1 and .totalPages >= 1 and any(.items[]; .id == $id and .name == "CI Smoke Campaign" and .status == "ACTIVE")' > /dev/null

TARGET_URL="https://example.com/ci-smoke-landing?utm_source=douyin"
LINK_BODY=$(curl_with_timeout -fsS -X POST "${BASE_URL}/api/campaigns/${CREATED_ID}/tracking-links" \
  -H "Content-Type: application/json" \
  -d "{\"channel\":\"douyin\",\"targetUrl\":\"${TARGET_URL}\"}")
echo "POST /api/campaigns/${CREATED_ID}/tracking-links response: ${LINK_BODY}"
LINK_ID=$(printf '%s' "${LINK_BODY}" | jq -er '.id | numbers')
SHORT_CODE=$(printf '%s' "${LINK_BODY}" | jq -er '.shortCode | strings')
printf '%s' "${LINK_BODY}" | jq -e --argjson cid "${CREATED_ID}" --arg url "${TARGET_URL}" \
  '.campaignId == $cid and .channel == "douyin" and .targetUrl == $url and .status == "DRAFT"' > /dev/null

ACTIVATE_LINK_BODY=$(curl_with_timeout -fsS -X PATCH "${BASE_URL}/api/tracking-links/${LINK_ID}/status" \
  -H "Content-Type: application/json" \
  -d '{"status":"ACTIVE"}')
echo "PATCH /api/tracking-links/${LINK_ID}/status response: ${ACTIVATE_LINK_BODY}"
printf '%s' "${ACTIVATE_LINK_BODY}" | jq -e --argjson lid "${LINK_ID}" '.id == $lid and .status == "ACTIVE"' > /dev/null

REDIRECT_RESPONSE=$(curl_with_timeout -sS -i \
  -H "Referer: https://smoke.example.com/feed" \
  -H "User-Agent: CI-Smoke-Test/1.0" \
  -H "X-Forwarded-For: 203.0.113.10, 10.0.0.1" \
  "${BASE_URL}/r/${SHORT_CODE}" | tr -d '\r')
echo "GET /r/${SHORT_CODE} response:"
printf '%s\n' "${REDIRECT_RESPONSE}"

STATUS_LINE=$(printf '%s\n' "${REDIRECT_RESPONSE}" | head -n 1)
printf '%s' "${STATUS_LINE}" | grep -Eq '^HTTP/[0-9.]+ 302([[:space:]]|$)'

LOCATION_HEADER=$(printf '%s\n' "${REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^location:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
CACHE_CONTROL_HEADER=$(printf '%s\n' "${REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^cache-control:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
test "${LOCATION_HEADER}" = "${TARGET_URL}"
printf '%s' "${CACHE_CONTROL_HEADER}" | grep -iq "no-store"

SECOND_REDIRECT_RESPONSE=$(curl_with_timeout -sS -i \
  -H "Referer: https://smoke.example.com/feed-repeat" \
  -H "User-Agent: CI-Smoke-Test/1.0" \
  "${BASE_URL}/r/${SHORT_CODE}" | tr -d '\r')
echo "Second GET /r/${SHORT_CODE} response (L1 Caffeine / L2 Redis cache hit):"
printf '%s\n' "${SECOND_REDIRECT_RESPONSE}"

SECOND_STATUS_LINE=$(printf '%s\n' "${SECOND_REDIRECT_RESPONSE}" | head -n 1)
printf '%s' "${SECOND_STATUS_LINE}" | grep -Eq '^HTTP/[0-9.]+ 302([[:space:]]|$)'

SECOND_LOCATION_HEADER=$(printf '%s\n' "${SECOND_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^location:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
SECOND_CACHE_CONTROL_HEADER=$(printf '%s\n' "${SECOND_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^cache-control:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
test "${SECOND_LOCATION_HEADER}" = "${TARGET_URL}"
printf '%s' "${SECOND_CACHE_CONTROL_HEADER}" | grep -iq "no-store"

wait_for_campaign_stats "${CREATED_ID}" 2 "douyin"
wait_for_hotkey_sample "${SHORT_CODE}" 1

# Verify risk-control emergency block -> immediate 410 Gone (CAMPAIGN_BLOCKED) -> unblock -> 302 Found restored
BLOCK_CAMPAIGN_BODY=$(curl_with_timeout -fsS -X POST "${BASE_URL}/api/campaigns/${CREATED_ID}/block" \
  -H "Content-Type: application/json" \
  -d '{"reason":"smoke-risk-drill"}')
echo "POST /api/campaigns/${CREATED_ID}/block response: ${BLOCK_CAMPAIGN_BODY}"
printf '%s' "${BLOCK_CAMPAIGN_BODY}" | jq -e --argjson id "${CREATED_ID}" \
  '.id == $id and .status == "BLOCKED" and .banVersion == 1 and .blockReason == "smoke-risk-drill" and .blockedAt != null' > /dev/null

BLOCKED_REDIRECT_RESPONSE=$(curl_with_timeout -sS -i "${BASE_URL}/r/${SHORT_CODE}" | tr -d '\r')
echo "GET /r/${SHORT_CODE} after campaign BLOCKED:"
printf '%s\n' "${BLOCKED_REDIRECT_RESPONSE}"
BLOCKED_STATUS_LINE=$(printf '%s\n' "${BLOCKED_REDIRECT_RESPONSE}" | head -n 1)
printf '%s' "${BLOCKED_STATUS_LINE}" | grep -Eq '^HTTP/[0-9.]+ 410([[:space:]]|$)'
BLOCKED_LOCATION_HEADER=$(printf '%s\n' "${BLOCKED_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^location:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
BLOCKED_CACHE_CONTROL_HEADER=$(printf '%s\n' "${BLOCKED_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^cache-control:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
test -z "${BLOCKED_LOCATION_HEADER}"
printf '%s' "${BLOCKED_CACHE_CONTROL_HEADER}" | grep -iq "no-store"
BLOCKED_BODY=$(printf '%s\n' "${BLOCKED_REDIRECT_RESPONSE}" | awk 'found {print} /^$/ {found=1}')
printf '%s' "${BLOCKED_BODY}" | jq -e '.code == "CAMPAIGN_BLOCKED"' > /dev/null

UNBLOCK_CAMPAIGN_BODY=$(curl_with_timeout -fsS -X POST "${BASE_URL}/api/campaigns/${CREATED_ID}/unblock" \
  -H "Content-Type: application/json" \
  -d '{"targetStatus":"ACTIVE"}')
echo "POST /api/campaigns/${CREATED_ID}/unblock response: ${UNBLOCK_CAMPAIGN_BODY}"
printf '%s' "${UNBLOCK_CAMPAIGN_BODY}" | jq -e --argjson id "${CREATED_ID}" \
  '.id == $id and .status == "ACTIVE" and .banVersion == 2 and .blockReason == null and .blockedAt == null' > /dev/null

UNBLOCKED_REDIRECT_RESPONSE=$(curl_with_timeout -sS -i \
  -H "Referer: https://smoke.example.com/feed-unblocked" \
  -H "User-Agent: CI-Smoke-Test/1.0" \
  "${BASE_URL}/r/${SHORT_CODE}" | tr -d '\r')
echo "GET /r/${SHORT_CODE} after campaign unblocked:"
printf '%s\n' "${UNBLOCKED_REDIRECT_RESPONSE}"
UNBLOCKED_STATUS_LINE=$(printf '%s\n' "${UNBLOCKED_REDIRECT_RESPONSE}" | head -n 1)
printf '%s' "${UNBLOCKED_STATUS_LINE}" | grep -Eq '^HTTP/[0-9.]+ 302([[:space:]]|$)'
UNBLOCKED_LOCATION_HEADER=$(printf '%s\n' "${UNBLOCKED_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^location:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
UNBLOCKED_CACHE_CONTROL_HEADER=$(printf '%s\n' "${UNBLOCKED_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^cache-control:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
test "${UNBLOCKED_LOCATION_HEADER}" = "${TARGET_URL}"
printf '%s' "${UNBLOCKED_CACHE_CONTROL_HEADER}" | grep -iq "no-store"

# Verify L2 Redis cache invalidation after tracking link status write commit
DISABLE_LINK_BODY=$(curl_with_timeout -fsS -X PATCH "${BASE_URL}/api/tracking-links/${LINK_ID}/status" \
  -H "Content-Type: application/json" \
  -d '{"status":"DISABLED"}')
echo "PATCH /api/tracking-links/${LINK_ID}/status (DISABLED) response: ${DISABLE_LINK_BODY}"
printf '%s' "${DISABLE_LINK_BODY}" | jq -e --argjson lid "${LINK_ID}" '.id == $lid and .status == "DISABLED"' > /dev/null

DISABLED_REDIRECT_RESPONSE=$(curl_with_timeout -sS -i "${BASE_URL}/r/${SHORT_CODE}" | tr -d '\r')
echo "GET /r/${SHORT_CODE} after link DISABLED:"
printf '%s\n' "${DISABLED_REDIRECT_RESPONSE}"
DISABLED_STATUS_LINE=$(printf '%s\n' "${DISABLED_REDIRECT_RESPONSE}" | head -n 1)
printf '%s' "${DISABLED_STATUS_LINE}" | grep -Eq '^HTTP/[0-9.]+ 410([[:space:]]|$)'
DISABLED_LOCATION_HEADER=$(printf '%s\n' "${DISABLED_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^location:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
DISABLED_CACHE_CONTROL_HEADER=$(printf '%s\n' "${DISABLED_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^cache-control:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
test -z "${DISABLED_LOCATION_HEADER}"
printf '%s' "${DISABLED_CACHE_CONTROL_HEADER}" | grep -iq "no-store"
DISABLED_BODY=$(printf '%s\n' "${DISABLED_REDIRECT_RESPONSE}" | awk 'found {print} /^$/ {found=1}')
printf '%s' "${DISABLED_BODY}" | jq -e '.code == "TRACKING_LINK_DISABLED"' > /dev/null

# Re-activate tracking link and verify 302 resumes and re-populates L2 cache
REACTIVATE_LINK_BODY=$(curl_with_timeout -fsS -X PATCH "${BASE_URL}/api/tracking-links/${LINK_ID}/status" \
  -H "Content-Type: application/json" \
  -d '{"status":"ACTIVE"}')
echo "PATCH /api/tracking-links/${LINK_ID}/status (ACTIVE) response: ${REACTIVATE_LINK_BODY}"
printf '%s' "${REACTIVATE_LINK_BODY}" | jq -e --argjson lid "${LINK_ID}" '.id == $lid and .status == "ACTIVE"' > /dev/null

REACTIVATED_REDIRECT_RESPONSE=$(curl_with_timeout -sS -i \
  -H "Referer: https://smoke.example.com/feed-reactivated" \
  -H "User-Agent: CI-Smoke-Test/1.0" \
  "${BASE_URL}/r/${SHORT_CODE}" | tr -d '\r')
echo "GET /r/${SHORT_CODE} after link re-activated:"
printf '%s\n' "${REACTIVATED_REDIRECT_RESPONSE}"
REACTIVATED_STATUS_LINE=$(printf '%s\n' "${REACTIVATED_REDIRECT_RESPONSE}" | head -n 1)
printf '%s' "${REACTIVATED_STATUS_LINE}" | grep -Eq '^HTTP/[0-9.]+ 302([[:space:]]|$)'
REACTIVATED_LOCATION_HEADER=$(printf '%s\n' "${REACTIVATED_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^location:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
REACTIVATED_CACHE_CONTROL_HEADER=$(printf '%s\n' "${REACTIVATED_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^cache-control:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
test "${REACTIVATED_LOCATION_HEADER}" = "${TARGET_URL}"
printf '%s' "${REACTIVATED_CACHE_CONTROL_HEADER}" | grep -iq "no-store"

# Verify L2 Redis cache invalidation after campaign update commit
PAUSE_CAMPAIGN_BODY=$(curl_with_timeout -fsS -X PUT "${BASE_URL}/api/campaigns/${CREATED_ID}" \
  -H "Content-Type: application/json" \
  -d '{"name":"CI Smoke Campaign","status":"PAUSED"}')
echo "PUT /api/campaigns/${CREATED_ID} (PAUSED) response: ${PAUSE_CAMPAIGN_BODY}"
printf '%s' "${PAUSE_CAMPAIGN_BODY}" | jq -e --argjson id "${CREATED_ID}" '.id == $id and .status == "PAUSED"' > /dev/null

PAUSED_CAMPAIGN_REDIRECT_RESPONSE=$(curl_with_timeout -sS -i "${BASE_URL}/r/${SHORT_CODE}" | tr -d '\r')
echo "GET /r/${SHORT_CODE} after campaign PAUSED:"
printf '%s\n' "${PAUSED_CAMPAIGN_REDIRECT_RESPONSE}"
PAUSED_STATUS_LINE=$(printf '%s\n' "${PAUSED_CAMPAIGN_REDIRECT_RESPONSE}" | head -n 1)
printf '%s' "${PAUSED_STATUS_LINE}" | grep -Eq '^HTTP/[0-9.]+ 410([[:space:]]|$)'
PAUSED_LOCATION_HEADER=$(printf '%s\n' "${PAUSED_CAMPAIGN_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^location:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
PAUSED_CACHE_CONTROL_HEADER=$(printf '%s\n' "${PAUSED_CAMPAIGN_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^cache-control:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
test -z "${PAUSED_LOCATION_HEADER}"
printf '%s' "${PAUSED_CACHE_CONTROL_HEADER}" | grep -iq "no-store"
PAUSED_BODY=$(printf '%s\n' "${PAUSED_CAMPAIGN_REDIRECT_RESPONSE}" | awk 'found {print} /^$/ {found=1}')
printf '%s' "${PAUSED_BODY}" | jq -e '.code == "CAMPAIGN_PAUSED"' > /dev/null

# Verify missing short code returns 404 (intercepted by Redis BitMap Bloom filter)
MISSING_REDIRECT_RESPONSE=$(curl_with_timeout -sS -i "${BASE_URL}/r/zzNonExist99" | tr -d '\r')
echo "GET /r/zzNonExist99 response:"
printf '%s\n' "${MISSING_REDIRECT_RESPONSE}"
MISSING_STATUS_LINE=$(printf '%s\n' "${MISSING_REDIRECT_RESPONSE}" | head -n 1)
printf '%s' "${MISSING_STATUS_LINE}" | grep -Eq '^HTTP/[0-9.]+ 404([[:space:]]|$)'
MISSING_LOCATION_HEADER=$(printf '%s\n' "${MISSING_REDIRECT_RESPONSE}" | awk 'tolower($0) ~ /^location:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')
test -z "${MISSING_LOCATION_HEADER}"
MISSING_BODY=$(printf '%s\n' "${MISSING_REDIRECT_RESPONSE}" | awk 'found {print} /^$/ {found=1}')
printf '%s' "${MISSING_BODY}" | jq -e '.code == "TRACKING_LINK_NOT_FOUND"' > /dev/null

wait_for_campaign_stats "${CREATED_ID}" 4 "douyin"

if [ "${STATS_ROCKETMQ_ENABLED:-false}" = "true" ]; then
  PRODUCE_OK_BODY=$(curl_with_timeout -fsS "${BASE_URL}/actuator/metrics/campaignlink.stats.mq.produce?tag=result:success")
  PRODUCE_FAIL_BODY=$(curl_with_timeout -fsS "${BASE_URL}/actuator/metrics/campaignlink.stats.mq.produce?tag=result:failed")
  CONSUME_APPLIED_BODY=$(curl_with_timeout -fsS "${BASE_URL}/actuator/metrics/campaignlink.stats.mq.consume?tag=result:applied")
  CONSUME_RETRY_BODY=$(curl_with_timeout -fsS "${BASE_URL}/actuator/metrics/campaignlink.stats.mq.consume?tag=result:retry")
  CONSUME_MALFORMED_BODY=$(curl_with_timeout -fsS "${BASE_URL}/actuator/metrics/campaignlink.stats.mq.consume?tag=result:malformed")

  PRODUCE_OK=$(printf '%s' "${PRODUCE_OK_BODY}" | jq -er '.measurements[] | select(.statistic == "COUNT") | .value')
  PRODUCE_FAIL=$(printf '%s' "${PRODUCE_FAIL_BODY}" | jq -er '.measurements[] | select(.statistic == "COUNT") | .value')
  CONSUME_APPLIED=$(printf '%s' "${CONSUME_APPLIED_BODY}" | jq -er '.measurements[] | select(.statistic == "COUNT") | .value')
  CONSUME_RETRY=$(printf '%s' "${CONSUME_RETRY_BODY}" | jq -er '.measurements[] | select(.statistic == "COUNT") | .value')
  CONSUME_MALFORMED=$(printf '%s' "${CONSUME_MALFORMED_BODY}" | jq -er '.measurements[] | select(.statistic == "COUNT") | .value')

  echo "RocketMQ stats metrics verified: produce_success=${PRODUCE_OK}, produce_failed=${PRODUCE_FAIL}, consume_applied=${CONSUME_APPLIED}, consume_retry=${CONSUME_RETRY}, consume_malformed=${CONSUME_MALFORMED}"
  awk -v ok="${PRODUCE_OK}" 'BEGIN { exit (ok > 0 ? 0 : 1) }'
  awk -v fail="${PRODUCE_FAIL}" 'BEGIN { exit (fail == 0 ? 0 : 1) }'
  awk -v app="${CONSUME_APPLIED}" 'BEGIN { exit (app > 0 ? 0 : 1) }'
  awk -v ret="${CONSUME_RETRY}" 'BEGIN { exit (ret == 0 ? 0 : 1) }'
  awk -v mal="${CONSUME_MALFORMED}" 'BEGIN { exit (mal == 0 ? 0 : 1) }'
fi

grep -q "启动预热 Redis 布隆过滤器完成" "${APP_LOG}"
grep -q "启动同步风控封禁态完成" "${APP_LOG}"

if grep -E "WARN.*LocalRouteCache|ERROR.*LocalRouteCache|WARN.*RedisRouteCache|ERROR.*RedisRouteCache|WARN.*RouteCacheInvalidationListener|ERROR.*RouteCacheInvalidationListener|WARN.*RouteDistributedLock|ERROR.*RouteDistributedLock|WARN.*RouteBloomFilter|ERROR.*RouteBloomFilter|WARN.*RedisCircuitBreaker|ERROR.*RedisCircuitBreaker|WARN.*RouteDbBacksourceLimiter|ERROR.*RouteDbBacksourceLimiter|WARN.*RedirectServiceImpl|ERROR.*RedirectServiceImpl|WARN.*AsyncAggregatingClickEventRecorder|ERROR.*AsyncAggregatingClickEventRecorder|WARN.*StatsDegradationController|ERROR.*StatsDegradationController|WARN.*RocketMqClickBatchDispatcher|ERROR.*RocketMqClickBatchDispatcher|WARN.*ClickStatsRocketMqConsumer|ERROR.*ClickStatsRocketMqConsumer|WARN.*HeavyKeeperHotkeyDetector|ERROR.*HeavyKeeperHotkeyDetector|WARN.*DefaultHotkeyPromotionManager|ERROR.*DefaultHotkeyPromotionManager|WARN.*CampaignBanRegistry|ERROR.*CampaignBanRegistry|WARN.*DefaultCampaignBanRegistry|ERROR.*DefaultCampaignBanRegistry|WARN.*CampaignBanSyncRunner|ERROR.*CampaignBanSyncRunner|L2 Redis 路由缓存|L1 本地路由缓存|L1 路由缓存后台异步刷新|路由分布式锁|布隆过滤器失败|布隆过滤器中断|布隆过滤器返回异常|校验 Redis 布隆过滤器连通性失败|Redis 熔断器|MySQL 路由回源|路由回源限流|异步点击聚合队列已满|异步点击聚合批次落库失败|异步点击聚合器关闭等待超时|统计链路自动降级|统计链路处于 Level 2|序列化点击统计批次失败|发送点击统计批次到 RocketMQ|RocketMQ 发送点击统计批次返回非 SEND_OK|忽略无法反序列化的点击统计 RocketMQ 毒丸消息|消费点击统计批次落库失败|热点采样队列已满|热点探测器关闭等待超时|启动同步风控封禁态失败|读取 Redis 风控封禁态失败|写入 Redis 风控封禁态失败" "${APP_LOG}"; then
  echo "Unexpected route cache, Bloom filter, distributed lock, Redis circuit breaker, DB backsource limiter, async click aggregator, RocketMQ, or hotkey detector warning/error found in application log!"
  exit 1
fi

echo "Integration smoke test passed."
