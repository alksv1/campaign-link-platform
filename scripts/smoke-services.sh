#!/usr/bin/env bash
set -euo pipefail

short=http://127.0.0.1:8081
campaign=http://127.0.0.1:8082
api=$campaign/api/v1
tmp=$(mktemp -d)
short_pid=
campaign_pid=

cleanup() {
  local rc=$?
  for pid in "$campaign_pid" "$short_pid"; do
    if [[ -n $pid ]]; then
      kill -TERM "$pid" 2>/dev/null || true
      wait "$pid" || true
    fi
  done
  if (( rc != 0 )); then
    tail -n 160 short.log campaign.log || true
  fi
  rm -rf "$tmp"
}
trap cleanup EXIT

stop() {
  local rc=0
  kill -TERM "$1"
  wait "$1" || rc=$?
  [[ $rc == 0 || $rc == 143 ]]
}

http() {
  curl --connect-timeout 2 --max-time 10 -sS "$@"
}

ready() {
  for _ in {1..90}; do
    kill -0 "$2" || return 1
    if http -f "$1/actuator/health" 2>/dev/null |
      jq -e '.status == "UP" and .components.db.status == "UP" and .components.redis.status == "UP"' >/dev/null; then
      return
    fi
    sleep 1
  done
  echo "Health timeout for $1" >&2
  return 1
}

db='jdbc:mysql://127.0.0.1:3306'
options='allowPublicKeyRetrieval=true&connectionTimeZone=%2B08:00&forceConnectionTimeZoneToSession=true'
SERVER_PORT=8081 MYSQL_USER=shortlink MYSQL_PASSWORD="$SHORT_DB_PASSWORD" \
  SPRING_DATASOURCE_URL="$db/short_link_db?$options" java -jar dist/short/*.jar >short.log 2>&1 &
short_pid=$!
SERVER_PORT=8082 MYSQL_USER=campaign MYSQL_PASSWORD="$CAMPAIGN_DB_PASSWORD" \
  CAMPAIGN_ADMIN_ENABLED="${CAMPAIGN_ADMIN_ENABLED:-true}" \
  SPRING_DATASOURCE_URL="$db/campaign_db?$options" java -jar dist/campaign/*.jar >campaign.log 2>&1 &
campaign_pid=$!
ready "$short" "$short_pid"
ready "$campaign" "$campaign_pid"

unauthorized() {
  [[ $(http -o "$tmp/body" -w '%{http_code}' "$api/campaigns" "$@") == 401 ]]
  jq -e '.code == "UNAUTHORIZED"' "$tmp/body" >/dev/null
}

unauthorized
login=$(jq -nc '{username:env.CAMPAIGN_ADMIN_USERNAME,password:env.CAMPAIGN_ADMIN_PASSWORD}')
token=$(http -f "$api/auth/login" --json "$login" | jq -er '.data | select(.tokenType == "Bearer") | .accessToken')
auth="Authorization: Bearer $token"
call() {
  http -f -H "$auth" "$api/$1" "${@:2}"
}
call auth/me | jq -e '.data.username == env.CAMPAIGN_ADMIN_USERNAME'
echo '[1/9] Anonymous rejection, login and identity verified'

id=$(call campaigns --json '{"name":"Smoke","status":"ACTIVE"}' | jq -er '.data.id')
root=campaigns/$id
create_link() {
  call "$root/links" -H "Idempotency-Key: smoke-$1" \
    --json "$(jq -nc --arg channel "$1" '{channel:$channel,targetUrl:"https://example.com/original"}')" |
    jq -er '.data.shortCode'
}
first=$(create_link wechat)
second=$(create_link douyin)
[[ $first != "$second" && $(create_link wechat) == "$first" ]]
call "$root/links" | jq -e '.data | length == 2'
echo '[2/9] Two channels and idempotent replay verified'

redirect() {
  [[ $(http -A "$1" -o /dev/null -D "$tmp/headers" -w '%{http_code}' "$short/r/$first") == 302 ]]
  tr -d '\r' <"$tmp/headers" | grep -Fxi "Location: $2"
  grep -i '^Cache-Control: .*no-store' "$tmp/headers"
}
mobile='Mozilla/5.0 iPhone Mobile MicroMessenger/8.0'
desktop='Mozilla/5.0 (Windows NT 10.0) Firefox/128.0'
redirect "$mobile" https://example.com/original
echo '[3/9] Direct redirect and no-store verified'

call "links/$first/target-url" -X PUT --json '{"targetUrl":"https://example.com/new"}' |
  jq -e '.data.targetUrl == "https://example.com/new"'
redirect "$desktop" https://example.com/new
echo '[4/9] Hot update visible immediately'

redirect "$mobile" https://example.com/new
for _ in {1..60}; do
  if call "$root/stats" | jq -e '.data.totalClicks == 3' >/dev/null; then break; fi
  sleep 1
done
call "$root/stats" | jq -e '.data.totalClicks == 3 and .data.channels == [{channel:"wechat",clicks:3}]'
call "$root/stats/trend?channel=WeChat&shortCode=$first" |
  jq -e '.data.totalClicks == 3 and ([.data.points[].clicks] | add) == 3'
call "$root/stats/links" | jq -e --arg first "$first" --arg second "$second" \
  '[.data.links[] | [.shortCode,.clicks]] == [[$first,3],[$second,0]]'
call "$root/stats/breakdown" | jq -e '
  .data.deviceStats == [{deviceType:"MOBILE",clicks:2},{deviceType:"DESKTOP",clicks:1}] and
  .data.browserStats == [{browserType:"WECHAT",clicks:2},{browserType:"FIREFOX",clicks:1}]'
echo '[5/9] RocketMQ counts, trend, zero-click link and UA breakdown verified'

wait_route() {
  local status
  for _ in {1..45}; do
    status=$(http -w '%{http_code}' -o "$tmp/body" "$short/r/$1")
    if [[ $status == "$2" ]]; then
      if [[ $status == 302 ]] || jq -e --arg code "$3" '.code == $code' "$tmp/body" >/dev/null; then
        return 0
      fi
    fi
    sleep 1
  done
  echo "Route $1 expected $2 $3, received $status" >&2
  cat "$tmp/body"
  return 1
}

call "links/$second/status" -X PATCH --json '{"status":"DISABLED"}' | jq -e '.data.status == "DISABLED"'
wait_route "$second" 410 SHORT_LINK_DISABLED
call "$root/block" -X POST | jq -e '.data.status == "BLOCKED" and .data.syncVersion == 1'
wait_route "$first" 410 SHORT_LINK_BLOCKED
wait_route "$second" 410 SHORT_LINK_BLOCKED
echo '[6/9] Campaign policy blocks both links'

call "$root/unblock" -X POST | jq -e '.data.status == "PAUSED" and .data.syncVersion == 1'
wait_route "$first" 410 SHORT_LINK_BLOCKED
wait_route "$second" 410 SHORT_LINK_BLOCKED
call "$root" -X PUT --json '{"name":"Smoke","status":"ACTIVE"}' |
  jq -e '.data.status == "ACTIVE" and .data.syncVersion == 2'
wait_route "$first" 302 ACTIVE
wait_route "$second" 410 SHORT_LINK_DISABLED
http -f "$campaign/actuator/metrics/campaign.outbox.delivery?tag=result:published" |
  jq -e '.measurements[0].value >= 2'
echo '[7/9] Unblock leaves both links blocked until explicit activation restores only the enabled link'

call auth/logout -X POST | jq -e '.code == "OK"'
unauthorized -H "$auth"
echo '[8/9] Logged-out JWT rejected'

stop "$campaign_pid"
campaign_pid=
redirect "$desktop" https://example.com/new
stop "$short_pid"
short_pid=
if grep -E '(^|[[:space:]])ERROR([[:space:]]|$)' short.log campaign.log; then
  exit 1
fi
echo '[9/9] Fault isolation, graceful shutdown and clean logs verified'
