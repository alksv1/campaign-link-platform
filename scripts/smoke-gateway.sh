#!/usr/bin/env bash
set -euo pipefail

gateway=http://127.0.0.1:8080
short1=http://127.0.0.1:8081
campaign=http://127.0.0.1:8082
short2=http://127.0.0.1:8083
nacos=http://127.0.0.1:8848
api=$gateway/api/v1

tmp=$(mktemp -d)
gateway_pid=
campaign_pid=
short1_pid=
short2_pid=

cleanup() {
  local rc=$?
  for pid in "$gateway_pid" "$campaign_pid" "$short2_pid" "$short1_pid"; do
    if [[ -n $pid ]] && kill -0 "$pid" 2>/dev/null; then
      kill -TERM "$pid" 2>/dev/null || true
      wait "$pid" || true
    fi
  done
  if (( rc != 0 )); then
    for log in gateway.log gateway-campaign.log gateway-short-1.log gateway-short-2.log; do
      if [[ -f $log ]]; then
        echo "===== $log (last 160 lines) ====="
        tail -n 160 "$log" || true
      fi
    done
  fi
  rm -rf "$tmp"
}
trap cleanup EXIT

stop_proc() {
  local rc=0
  kill -TERM "$1"
  wait "$1" || rc=$?
  [[ $rc == 0 || $rc == 143 ]]
}

http() {
  curl --connect-timeout 2 --max-time 10 -sS "$@"
}

ready_with_db() {
  for _ in {1..90}; do
    kill -0 "$2" || return 1
    if http -f "$1/actuator/health" 2>/dev/null |
      jq -e '.status == "UP" and .components.db.status == "UP" and .components.redis.status == "UP"' >/dev/null; then
      return 0
    fi
    sleep 1
  done
  echo "Health timeout for $1" >&2
  return 1
}

ready_gateway() {
  for _ in {1..90}; do
    kill -0 "$2" || return 1
    if http -f "$1/actuator/health" 2>/dev/null |
      jq -e '.status == "UP" and .components.redis.status == "UP"' >/dev/null; then
      return 0
    fi
    sleep 1
  done
  echo "Health timeout for $1" >&2
  return 1
}

wait_nacos_instances() {
  local service=$1 expected=$2 count=0
  for _ in {1..60}; do
    count=$(http -f "$nacos/nacos/v1/ns/instance/list?serviceName=$service" 2>/dev/null |
      jq -r '[.hosts[]? | select(.healthy == true and .enabled == true)] | length' 2>/dev/null || echo 0)
    if [[ $count == "$expected" ]]; then
      return 0
    fi
    sleep 1
  done
  echo "Nacos expected $expected healthy instances for $service, saw $count" >&2
  http "$nacos/nacos/v1/ns/instance/list?serviceName=$service" || true
  return 1
}

redirect_metric_count() {
  http -f "$1/actuator/metrics/redirect.requests" |
    jq -er '[.measurements[] | select(.statistic == "COUNT") | .value] | add // 0 | floor'
}

db='jdbc:mysql://127.0.0.1:3306'
options='allowPublicKeyRetrieval=true&connectionTimeZone=%2B08:00&forceConnectionTimeZoneToSession=true'

# Launch short-link-service #1 first so Flyway migration runs cleanly once
SERVER_PORT=8081 MYSQL_USER=shortlink MYSQL_PASSWORD="$SHORT_DB_PASSWORD" \
  SPRING_DATASOURCE_URL="$db/short_link_db?$options" \
  SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT=6379 \
  CACHE_INVALIDATION_PUBSUB_ENABLED=true \
  NACOS_DISCOVERY_ENABLED=true NACOS_SERVER_ADDR=127.0.0.1:8848 NACOS_REGISTER_IP=127.0.0.1 \
  java -jar dist/short/*.jar >gateway-short-1.log 2>&1 &
short1_pid=$!
ready_with_db "$short1" "$short1_pid"

# Launch short-link-service #2 on 8083
SERVER_PORT=8083 MYSQL_USER=shortlink MYSQL_PASSWORD="$SHORT_DB_PASSWORD" \
  SPRING_DATASOURCE_URL="$db/short_link_db?$options" \
  SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT=6379 \
  CACHE_INVALIDATION_PUBSUB_ENABLED=true \
  NACOS_DISCOVERY_ENABLED=true NACOS_SERVER_ADDR=127.0.0.1:8848 NACOS_REGISTER_IP=127.0.0.1 \
  java -jar dist/short/*.jar >gateway-short-2.log 2>&1 &
short2_pid=$!
ready_with_db "$short2" "$short2_pid"

# Launch campaign-service on 8082 using Nacos lb://short-link-service
SERVER_PORT=8082 MYSQL_USER=campaign MYSQL_PASSWORD="$CAMPAIGN_DB_PASSWORD" \
  CAMPAIGN_ADMIN_ENABLED="${CAMPAIGN_ADMIN_ENABLED:-true}" \
  SPRING_DATASOURCE_URL="$db/campaign_db?$options" \
  SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT=6379 \
  SHORT_LINK_BASE_URL=lb://short-link-service \
  LOADBALANCER_CACHE_TTL=2s \
  NACOS_DISCOVERY_ENABLED=true NACOS_SERVER_ADDR=127.0.0.1:8848 NACOS_REGISTER_IP=127.0.0.1 \
  java -jar dist/campaign/*.jar >gateway-campaign.log 2>&1 &
campaign_pid=$!
ready_with_db "$campaign" "$campaign_pid"

# Launch gateway on 8080 routing /r/** and /api/v1/** via Nacos lb://
SERVER_PORT=8080 \
  SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT=6379 \
  GATEWAY_SHORT_LINK_URI=lb://short-link-service \
  GATEWAY_CAMPAIGN_URI=lb://campaign-service \
  LOADBALANCER_CACHE_TTL=2s \
  NACOS_DISCOVERY_ENABLED=true NACOS_SERVER_ADDR=127.0.0.1:8848 NACOS_REGISTER_IP=127.0.0.1 \
  java -jar dist/gateway/*.jar >gateway.log 2>&1 &
gateway_pid=$!
ready_gateway "$gateway" "$gateway_pid"

http -f "$gateway/actuator/health/liveness" | jq -e '.status == "UP"' >/dev/null
http -f "$gateway/actuator/health/readiness" | jq -e '.status == "UP"' >/dev/null
if [[ -n ${MANAGEMENT_ENDPOINTS_INCLUDE:-} ]]; then
  http -f "$gateway/actuator/prometheus" >"$tmp/prometheus"
  grep -q 'jvm_' "$tmp/prometheus"
else
  [[ $(http -o /dev/null -w '%{http_code}' "$gateway/actuator/prometheus") == 404 ]]
fi

wait_nacos_instances short-link-service 2
wait_nacos_instances campaign-service 1
wait_nacos_instances gateway 1
# Allow Spring Cloud LoadBalancer cache (2s TTL) to pick up both short-link-service instances
sleep 3
echo '[0/7] All 4 services healthy and registered in Nacos (2x short-link, 1x campaign, 1x gateway)'

# 1. Perimeter security through gateway
[[ $(http -H "X-Request-Id: gw-smoke-sec-1" -H "X-Internal-Token: $SHORT_LINK_INTERNAL_TOKEN" \
  -D "$tmp/headers" -o "$tmp/body" -w '%{http_code}' "$gateway/internal/v1/links") == 403 ]]
jq -e '.code == "FORBIDDEN" and .requestId == "gw-smoke-sec-1"' "$tmp/body" >/dev/null
tr -d '\r' <"$tmp/headers" >"$tmp/headers.clean"
grep -Fxqi 'X-Request-Id: gw-smoke-sec-1' "$tmp/headers.clean"

[[ $(http -D "$tmp/headers" -o "$tmp/body" -w '%{http_code}' "$api/campaigns") == 401 ]]
jq -e '.code == "UNAUTHORIZED"' "$tmp/body" >/dev/null
tr -d '\r' <"$tmp/headers" >"$tmp/headers.clean"
grep -Eiq '^X-Request-Id:[[:space:]]+[^[:space:]]+' "$tmp/headers.clean"

[[ $(http -X POST -o "$tmp/body" -w '%{http_code}' "$api/auth/login/evil") == 401 ]]
jq -e '.code == "UNAUTHORIZED"' "$tmp/body" >/dev/null
echo '[1/7] Gateway perimeter security (/internal 403, anonymous /api/v1 401, X-Request-Id) verified'

# 2. Auth, campaign & link creation + Idempotency-Key replay through gateway
login=$(jq -nc '{username:env.CAMPAIGN_ADMIN_USERNAME,password:env.CAMPAIGN_ADMIN_PASSWORD}')
token=$(http -f "$api/auth/login" --json "$login" |
  jq -er '.data | select(.tokenType == "Bearer") | .accessToken')
auth="Authorization: Bearer $token"
call() {
  http -f -H "$auth" "$api/$1" "${@:2}"
}

call auth/me -H 'X-User-Id: 99999' -H 'X-Username: spoofed' -H 'X-Internal-Token: spoofed' |
  jq -e '.data.username == env.CAMPAIGN_ADMIN_USERNAME' >/dev/null

id=$(call campaigns --json '{"name":"Gateway Smoke","status":"ACTIVE"}' | jq -er '.data.id')
root=campaigns/$id
create_link() {
  call "$root/links" -H "Idempotency-Key: gw-smoke-$1" \
    --json "$(jq -nc --arg channel "$1" '{channel:$channel,targetUrl:"https://example.com/gw-original"}')" |
    jq -er '.data.shortCode'
}
first=$(create_link wechat)
second=$(create_link douyin)
[[ $first != "$second" && $(create_link wechat) == "$first" ]]
call "$root/links" | jq -e '.data | length == 2' >/dev/null
echo '[2/7] Gateway login, campaign creation, lb:// link creation, and Idempotency-Key replay verified'

# 3. Multi-instance load balancing & cross-instance Redis Pub/Sub hot-update targetUrl
redirect_check() {
  local base=$1 ua=$2 expected_loc=$3
  [[ $(http -A "$ua" -o /dev/null -D "$tmp/headers" -w '%{http_code}' "$base/r/$first") == 302 ]]
  tr -d '\r' <"$tmp/headers" >"$tmp/headers.clean"
  grep -Fxqi "Location: $expected_loc" "$tmp/headers.clean"
  grep -iq '^Cache-Control:.*no-store' "$tmp/headers.clean"
  grep -Eiq '^X-Request-Id:[[:space:]]+[^[:space:]]+' "$tmp/headers.clean"
}

mobile='Mozilla/5.0 iPhone Mobile MicroMessenger/8.0'
desktop='Mozilla/5.0 (Windows NT 10.0) Firefox/128.0'

# Warm BOTH 8081 and 8083 L1 caches directly (2 mobile clicks)
redirect_check "$short1" "$mobile" https://example.com/gw-original
redirect_check "$short2" "$mobile" https://example.com/gw-original

before1=$(redirect_metric_count "$short1")
before2=$(redirect_metric_count "$short2")

# Send 2 redirects through gateway :8080 (2 mobile clicks; total 4 mobile)
redirect_check "$gateway" "$mobile" https://example.com/gw-original
redirect_check "$gateway" "$mobile" https://example.com/gw-original

# Hot-update targetUrl through gateway -> campaign-service -> lb://short-link-service -> Redis Pub/Sub
call "links/$first/target-url" -X PUT --json '{"targetUrl":"https://example.com/gw-updated"}' |
  jq -e '.data.targetUrl == "https://example.com/gw-updated"' >/dev/null
sleep 1

# Verify BOTH 8081 and 8083 immediately serve the NEW URL (2 desktop clicks)
redirect_check "$short1" "$desktop" https://example.com/gw-updated
redirect_check "$short2" "$desktop" https://example.com/gw-updated

# Verify gateway :8080 serves the NEW URL across both instances (1 mobile + 1 desktop; total 5 mobile, 3 desktop = 8)
redirect_check "$gateway" "$mobile" https://example.com/gw-updated
redirect_check "$gateway" "$desktop" https://example.com/gw-updated

after1=$(redirect_metric_count "$short1")
after2=$(redirect_metric_count "$short2")
delta1=$((after1 - before1))
delta2=$((after2 - before2))
echo "Multi-instance redirect deltas (1 direct + gateway LB): short1=+$delta1, short2=+$delta2"
(( delta1 > 1 && delta2 > 1 && delta1 + delta2 == 6 ))
echo '[3/7] Multi-instance Nacos load balancing and cross-instance Pub/Sub hot-update verified'

# 4. End-to-end RocketMQ stats through gateway (5 mobile/wechat + 3 desktop/firefox = 8 clicks; second link 0 clicks)
for _ in {1..60}; do
  if call "$root/stats" | jq -e '.data.totalClicks == 8' >/dev/null; then
    break
  fi
  sleep 1
done
call "$root/stats" | jq -e '.data.totalClicks == 8 and .data.channels == [{channel:"wechat",clicks:8}]' >/dev/null
call "$root/stats/trend?channel=WeChat&shortCode=$first" |
  jq -e '.data.totalClicks == 8 and ([.data.points[].clicks] | add) == 8' >/dev/null
call "$root/stats/links" | jq -e --arg first "$first" --arg second "$second" \
  '[.data.links[] | [.shortCode,.clicks]] == [[$first,8],[$second,0]]' >/dev/null
call "$root/stats/breakdown" | jq -e '
  .data.deviceStats == [{deviceType:"MOBILE",clicks:5},{deviceType:"DESKTOP",clicks:3}] and
  .data.browserStats == [{browserType:"WECHAT",clicks:5},{browserType:"FIREFOX",clicks:3}]' >/dev/null
echo '[4/7] End-to-end RocketMQ stats, trend, 0-click link preservation, and UA breakdown verified through gateway'

# 5. Multi-instance campaign block & unblock preserving disabled link
wait_route() {
  local base=$1 code=$2 expected_status=$3 expected_code=$4 status
  for _ in {1..45}; do
    status=$(http -w '%{http_code}' -o "$tmp/body" -D "$tmp/headers" "$base/r/$code")
    if [[ $status == "$expected_status" ]]; then
      if [[ $status == 302 ]]; then
        tr -d '\r' <"$tmp/headers" >"$tmp/headers.clean"
        if grep -Fxqi "Location: $expected_code" "$tmp/headers.clean"; then
          return 0
        fi
      elif jq -e --arg code "$expected_code" '.code == $code' "$tmp/body" >/dev/null; then
        return 0
      fi
    fi
    sleep 1
  done
  echo "Route $base/r/$code expected $expected_status $expected_code, received $status" >&2
  cat "$tmp/body" || true
  return 1
}

call "links/$second/status" -X PATCH --json '{"status":"DISABLED"}' | jq -e '.data.status == "DISABLED"' >/dev/null
wait_route "$short1" "$second" 410 SHORT_LINK_DISABLED
wait_route "$short2" "$second" 410 SHORT_LINK_DISABLED
wait_route "$gateway" "$second" 410 SHORT_LINK_DISABLED

call "$root/block" -X POST | jq -e '.data.syncVersion == 1' >/dev/null
wait_route "$short1" "$first" 410 SHORT_LINK_BLOCKED
wait_route "$short2" "$first" 410 SHORT_LINK_BLOCKED
wait_route "$short1" "$second" 410 SHORT_LINK_BLOCKED
wait_route "$short2" "$second" 410 SHORT_LINK_BLOCKED

call "$root/unblock" -X POST | jq -e '.data.syncVersion == 2' >/dev/null
wait_route "$short1" "$first" 302 https://example.com/gw-updated
wait_route "$short2" "$first" 302 https://example.com/gw-updated
wait_route "$short1" "$second" 410 SHORT_LINK_DISABLED
wait_route "$short2" "$second" 410 SHORT_LINK_DISABLED
echo '[5/7] Multi-instance campaign block/unblock via RocketMQ + Redis Pub/Sub verified (disabled link preserved)'

# 6. Edge JWT logout blacklist verification
call auth/logout -X POST | jq -e '.code == "OK"' >/dev/null
[[ $(http -H "$auth" -o "$tmp/body" -w '%{http_code}' "$api/campaigns") == 401 ]]
jq -e '.code == "UNAUTHORIZED" and .message == "Access token has been revoked"' "$tmp/body" >/dev/null
echo '[6/7] Edge JWT logout blacklist rejected directly at gateway (401) verified'

# 7. Fault isolation & multi-instance failover through gateway
stop_proc "$campaign_pid"
campaign_pid=
for _ in 1 2 3 4; do
  redirect_check "$gateway" "$desktop" https://example.com/gw-updated
done
echo 'Fault isolation verified: /r/{code} still returns 302 after campaign-service shutdown'

stop_proc "$short2_pid"
short2_pid=
wait_nacos_instances short-link-service 1
# Allow Spring Cloud LoadBalancer cache (2s TTL) to drop the deregistered instance
sleep 3
for _ in 1 2 3 4 5 6; do
  redirect_check "$gateway" "$desktop" https://example.com/gw-updated
done
echo 'Multi-instance failover verified: 6/6 gateway redirects succeeded via surviving short-link-service #1'

stop_proc "$gateway_pid"
gateway_pid=
stop_proc "$short1_pid"
short1_pid=

if grep -E '(^|[[:space:]])ERROR([[:space:]]|$)' gateway.log gateway-campaign.log gateway-short-1.log gateway-short-2.log; then
  echo "Unexpected ERROR logs detected during gateway smoke run!" >&2
  exit 1
fi
echo '[7/7] Fault isolation, multi-instance failover, graceful shutdown, and clean logs verified'
echo 'Gateway multi-instance Nacos integration smoke test passed.'
