#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

BASE_URL="http://127.0.0.1:8080"
CODES_FILE="short_codes.txt"
META_FILE=""
CACHE_PROFILE="default"
SCENARIOS="uniform,hotkey"
THREADS="4"
CONNECTIONS="100"
WARMUP="10"
DURATION="30"
BREAKDOWN_INTERVAL="2"
COMPOSE_FILE="${SCRIPT_DIR}/docker-compose.bench.yaml"
IMAGE_TAG="unknown"
OUTPUT_DIR="bench-results"
HOT_COUNT="${HOT_COUNT:-2}"

INVALIDATOR_PID=""
STATS_PID=""
STATS_SECTION_FILE=""
TELEMETRY_SECTION_FILE=""
BREAKDOWN_WAVE_FILE=""

usage() {
  cat <<'EOF'
Usage: run_bench.sh [options]

Options:
  --base-url <url>             Target app base URL (default: http://127.0.0.1:8080)
  --codes-file <path>          Path to seeded short codes file (default: short_codes.txt)
  --meta-file <path>           Optional path to seed_meta.json with hotLinks for breakdown invalidation
  --cache-profile <name>       Cache profile label recorded in summary report (default: default)
  --scenarios <list>           Comma-separated scenarios: uniform,hotkey,penetration,breakdown (default: uniform,hotkey)
  --threads <n>                wrk threads (default: 4)
  --connections <n>            wrk concurrent connections (default: 100)
  --warmup <sec>               Warmup duration in seconds (default: 10)
  --duration <sec>             Formal sampling duration in seconds (default: 30)
  --breakdown-interval <sec>   Seconds between hotspot invalidation waves during breakdown (default: 2)
  --compose-file <path>        Docker Compose file for MySQL/Redis/app metrics (default: scripts/bench/docker-compose.bench.yaml)
  --image-tag <tag>            Image tag label recorded in summary report (default: unknown)
  --output-dir <dir>           Directory for raw logs and summary.md (default: bench-results)
  --hot-count <n>              Number of hot short codes for hotkey/penetration/breakdown (default: 2)
  -h, --help                   Show this help message
EOF
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --base-url)
      BASE_URL="$2"
      shift 2
      ;;
    --codes-file)
      CODES_FILE="$2"
      shift 2
      ;;
    --meta-file)
      META_FILE="$2"
      shift 2
      ;;
    --cache-profile)
      CACHE_PROFILE="$2"
      shift 2
      ;;
    --scenarios)
      SCENARIOS="$2"
      shift 2
      ;;
    --threads)
      THREADS="$2"
      shift 2
      ;;
    --connections)
      CONNECTIONS="$2"
      shift 2
      ;;
    --warmup)
      WARMUP="$2"
      shift 2
      ;;
    --duration)
      DURATION="$2"
      shift 2
      ;;
    --breakdown-interval)
      BREAKDOWN_INTERVAL="$2"
      shift 2
      ;;
    --compose-file)
      COMPOSE_FILE="$2"
      shift 2
      ;;
    --image-tag)
      IMAGE_TAG="$2"
      shift 2
      ;;
    --output-dir)
      OUTPUT_DIR="$2"
      shift 2
      ;;
    --hot-count)
      HOT_COUNT="$2"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      usage >&2
      exit 1
      ;;
  esac
done

is_uint() {
  [[ "$1" =~ ^[0-9]+$ ]]
}

is_number() {
  [[ "$1" =~ ^[0-9]+(\.[0-9]+)?([eE][+-]?[0-9]+)?$ ]]
}

detect_python() {
  local candidate
  for candidate in python3 python; do
    if command -v "${candidate}" >/dev/null 2>&1 \
      && "${candidate}" -c 'import json, sys' >/dev/null 2>&1; then
      printf '%s' "${candidate}"
      return 0
    fi
  done
  printf ''
}

PYTHON_BIN="$(detect_python)"

if ! command -v wrk >/dev/null 2>&1; then
  echo "Error: wrk is not installed or not in PATH." >&2
  exit 1
fi

if ! is_uint "${THREADS}" || [ "${THREADS}" -lt 1 ]; then
  echo "Error: --threads must be a positive integer (got: ${THREADS})." >&2
  exit 1
fi

if ! is_uint "${CONNECTIONS}" || [ "${CONNECTIONS}" -lt 1 ]; then
  echo "Error: --connections must be a positive integer (got: ${CONNECTIONS})." >&2
  exit 1
fi

if ! is_uint "${WARMUP}"; then
  echo "Error: --warmup must be a non-negative integer (got: ${WARMUP})." >&2
  exit 1
fi

if ! is_uint "${DURATION}" || [ "${DURATION}" -lt 1 ]; then
  echo "Error: --duration must be a positive integer (got: ${DURATION})." >&2
  exit 1
fi

if ! is_uint "${BREAKDOWN_INTERVAL}" || [ "${BREAKDOWN_INTERVAL}" -lt 1 ]; then
  echo "Error: --breakdown-interval must be a positive integer (got: ${BREAKDOWN_INTERVAL})." >&2
  exit 1
fi

if ! is_uint "${HOT_COUNT}" || [ "${HOT_COUNT}" -lt 1 ]; then
  echo "Error: --hot-count must be a positive integer (got: ${HOT_COUNT})." >&2
  exit 1
fi

if [ ! -f "${CODES_FILE}" ]; then
  echo "Error: codes file not found: ${CODES_FILE}" >&2
  exit 1
fi

CODE_COUNT="$(awk 'NF {c++} END {print c+0}' "${CODES_FILE}")"
if [ "${CODE_COUNT}" -lt 1 ]; then
  echo "Error: codes file is empty: ${CODES_FILE}" >&2
  exit 1
fi

IFS=',' read -r -a SCENARIO_LIST <<< "${SCENARIOS}"
if [ "${#SCENARIO_LIST[@]}" -eq 0 ]; then
  echo "Error: --scenarios must specify at least one scenario." >&2
  exit 1
fi

for raw_scenario in "${SCENARIO_LIST[@]}"; do
  scenario="$(printf '%s' "${raw_scenario}" | tr -d '[:space:]')"
  case "${scenario}" in
    uniform|hotkey|penetration|breakdown) ;;
    *)
      echo "Error: unsupported scenario '${scenario}'. Allowed: uniform, hotkey, penetration, breakdown." >&2
      exit 1
      ;;
  esac
  if [ ! -f "${SCRIPT_DIR}/${scenario}.lua" ]; then
    echo "Error: Lua script not found: ${SCRIPT_DIR}/${scenario}.lua" >&2
    exit 1
  fi
done

mkdir -p "${OUTPUT_DIR}"

stop_breakdown_invalidator() {
  if [ -n "${INVALIDATOR_PID}" ]; then
    kill "${INVALIDATOR_PID}" 2>/dev/null || true
    wait "${INVALIDATOR_PID}" 2>/dev/null || true
    INVALIDATOR_PID=""
  fi
}

cleanup() {
  local exit_code=$?
  stop_breakdown_invalidator
  if [ -n "${STATS_PID}" ]; then
    kill "${STATS_PID}" 2>/dev/null || true
    wait "${STATS_PID}" 2>/dev/null || true
    STATS_PID=""
  fi
  if [ -n "${STATS_SECTION_FILE}" ]; then
    rm -f "${STATS_SECTION_FILE}"
  fi
  if [ -n "${TELEMETRY_SECTION_FILE}" ]; then
    rm -f "${TELEMETRY_SECTION_FILE}"
  fi
  if [ -n "${BREAKDOWN_WAVE_FILE}" ]; then
    rm -f "${BREAKDOWN_WAVE_FILE}"
  fi
  return "${exit_code}"
}

trap cleanup EXIT INT TERM

get_mysql_counters() {
  if [ ! -f "${COMPOSE_FILE}" ] || ! command -v docker >/dev/null 2>&1; then
    printf '||'
    return 0
  fi
  local raw
  raw="$(docker compose -f "${COMPOSE_FILE}" exec -T mysql sh -c \
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -h 127.0.0.1 -uroot -N -B -e "SHOW GLOBAL STATUS WHERE Variable_name IN ('\''Questions'\'', '\''Com_select'\'', '\''Com_insert'\'');"' \
    2>/dev/null | tr -d '\r' || true)"
  if [ -z "${raw}" ]; then
    printf '||'
    return 0
  fi
  printf '%s\n' "${raw}" | awk '
    $1 == "Questions"  { q = $2 }
    $1 == "Com_select" { s = $2 }
    $1 == "Com_insert" { i = $2 }
    END { printf "%s|%s|%s", q, s, i }
  '
}

get_redis_commands() {
  if [ ! -f "${COMPOSE_FILE}" ] || ! command -v docker >/dev/null 2>&1; then
    printf ''
    return 0
  fi
  docker compose -f "${COMPOSE_FILE}" exec -T redis redis-cli INFO stats \
    2>/dev/null | tr -d '\r' | awk -F: '$1 == "total_commands_processed" {print $2; exit}' || true
}

extract_hot_link_ids() {
  if [ -z "${META_FILE}" ] || [ ! -f "${META_FILE}" ]; then
    return 0
  fi
  if command -v jq >/dev/null 2>&1; then
    jq -r --argjson n "${HOT_COUNT}" \
      '(.hotLinks // [])[:$n] | map(.id | select(. != null)) | .[]' \
      "${META_FILE}" 2>/dev/null | tr -d '\r' || true
    return 0
  fi
  if [ -n "${PYTHON_BIN}" ]; then
    "${PYTHON_BIN}" -c '
import json, sys
path, limit = sys.argv[1], int(sys.argv[2])
try:
    with open(path, "r", encoding="utf-8") as fh:
        data = json.load(fh)
    for item in (data.get("hotLinks") or [])[:limit]:
        if isinstance(item, dict) and item.get("id") is not None:
            print(int(item["id"]))
except Exception:
    pass
' "${META_FILE}" "${HOT_COUNT}" 2>/dev/null | tr -d '\r' || true
  fi
}

extract_hot_short_codes() {
  tr -d '\r' < "${CODES_FILE}" | awk -v n="${HOT_COUNT}" '
    NF {
      gsub(/^[[:space:]]+|[[:space:]]+$/, "", $0);
      if (length($0) > 0) {
        print $0;
        c++;
        if (c >= n) exit;
      }
    }
  '
}

parse_metric_json_value() {
  local payload="$1"
  if [ -z "${payload}" ]; then
    printf ''
    return 0
  fi
  if command -v jq >/dev/null 2>&1; then
    printf '%s' "${payload}" | jq -r \
      '(.measurements // [] | map(select(.statistic == "COUNT") | .value)[0] // .measurements[0].value // empty)' \
      2>/dev/null | tr -d '\r' || true
    return 0
  fi
  if [ -n "${PYTHON_BIN}" ]; then
    "${PYTHON_BIN}" -c '
import json, sys
try:
    data = json.loads(sys.stdin.read())
    ms = data.get("measurements") or []
    val = None
    for m in ms:
        if isinstance(m, dict) and m.get("statistic") == "COUNT" and m.get("value") is not None:
            val = m["value"]
            break
    if val is None and ms and isinstance(ms[0], dict):
        val = ms[0].get("value")
    if val is not None:
        print(val)
except Exception:
    pass
' <<< "${payload}" 2>/dev/null | tr -d '\r' || true
    return 0
  fi
  printf '%s' "${payload}" | awk '
    match($0, /"value"[[:space:]]*:[[:space:]]*[0-9]+(\.[0-9]+)?([eE][+-]?[0-9]+)?/) {
      s = substr($0, RSTART, RLENGTH);
      sub(/.*:[[:space:]]*/, "", s);
      print s;
      exit;
    }
  ' || true
}

query_actuator_metric() {
  local metric_name="$1"
  local tag="${2:-}"
  if ! command -v curl >/dev/null 2>&1; then
    printf ''
    return 0
  fi
  local base="${BASE_URL%/}"
  local url="${base}/actuator/metrics/${metric_name}"
  if [ -n "${tag}" ]; then
    url="${url}?tag=${tag}"
  fi
  local payload
  payload="$(curl -fsS --connect-timeout 2 --max-time 3 "${url}" 2>/dev/null || true)"
  if [ -z "${payload}" ]; then
    printf ''
    return 0
  fi
  parse_metric_json_value "${payload}"
}

capture_cache_metrics() {
  local l1_hit l1_miss l1_bypass
  local bloom_passed bloom_rejected bloom_bypass bloom_not_ready bloom_error
  local l2_hit l2_miss l2_bypass l2_error
  local sf_leader sf_coalesced sf_bypass
  local lock_acquired lock_contended lock_bypass lock_error lock_fallback

  l1_hit="$(query_actuator_metric "campaignlink.cache.l1.requests" "result:hit")"
  l1_miss="$(query_actuator_metric "campaignlink.cache.l1.requests" "result:miss")"
  l1_bypass="$(query_actuator_metric "campaignlink.cache.l1.requests" "result:bypass")"

  bloom_passed="$(query_actuator_metric "campaignlink.cache.bloom.requests" "result:passed")"
  bloom_rejected="$(query_actuator_metric "campaignlink.cache.bloom.requests" "result:rejected")"
  bloom_bypass="$(query_actuator_metric "campaignlink.cache.bloom.requests" "result:bypass")"
  bloom_not_ready="$(query_actuator_metric "campaignlink.cache.bloom.requests" "result:not_ready")"
  bloom_error="$(query_actuator_metric "campaignlink.cache.bloom.requests" "result:error")"

  l2_hit="$(query_actuator_metric "campaignlink.cache.l2.requests" "result:hit")"
  l2_miss="$(query_actuator_metric "campaignlink.cache.l2.requests" "result:miss")"
  l2_bypass="$(query_actuator_metric "campaignlink.cache.l2.requests" "result:bypass")"
  l2_error="$(query_actuator_metric "campaignlink.cache.l2.requests" "result:error")"

  sf_leader="$(query_actuator_metric "campaignlink.cache.singleflight.requests" "result:leader")"
  sf_coalesced="$(query_actuator_metric "campaignlink.cache.singleflight.requests" "result:coalesced")"
  sf_bypass="$(query_actuator_metric "campaignlink.cache.singleflight.requests" "result:bypass")"

  lock_acquired="$(query_actuator_metric "campaignlink.cache.lock.acquire.requests" "result:acquired")"
  lock_contended="$(query_actuator_metric "campaignlink.cache.lock.acquire.requests" "result:contended")"
  lock_bypass="$(query_actuator_metric "campaignlink.cache.lock.acquire.requests" "result:bypass")"
  lock_error="$(query_actuator_metric "campaignlink.cache.lock.acquire.requests" "result:error")"
  lock_fallback="$(query_actuator_metric "campaignlink.cache.lock.fallback" "")"

  printf '%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s' \
    "${l1_hit}" "${l1_miss}" "${l1_bypass}" \
    "${bloom_passed}" "${bloom_rejected}" "${bloom_bypass}" "${bloom_not_ready}" "${bloom_error}" \
    "${l2_hit}" "${l2_miss}" "${l2_bypass}" "${l2_error}" \
    "${sf_leader}" "${sf_coalesced}" "${sf_bypass}" \
    "${lock_acquired}" "${lock_contended}" "${lock_bypass}" "${lock_error}" "${lock_fallback}"
}

run_breakdown_invalidator() {
  local mode="$1"
  local interval="$2"
  local wave_file="$3"
  shift 3
  local targets=("$@")
  local waves=0
  local sleep_pid=""

  set +e
  trap 'if [ -n "${sleep_pid}" ]; then kill "${sleep_pid}" 2>/dev/null || true; fi; exit 0' TERM INT

  printf '0\n' > "${wave_file}"

  while true; do
    sleep "${interval}" &
    sleep_pid=$!
    wait "${sleep_pid}" 2>/dev/null || exit 0
    sleep_pid=""

    if [ "${mode}" = "patch" ]; then
      local wave_ok=0
      local link_id
      local base="${BASE_URL%/}"
      for link_id in "${targets[@]}"; do
        if curl -fsS -o /dev/null --connect-timeout 3 --max-time 5 \
          -X PATCH \
          -H "Content-Type: application/json" \
          -d '{"status":"ACTIVE"}' \
          "${base}/api/tracking-links/${link_id}/status" 2>/dev/null; then
          wave_ok=$(( wave_ok + 1 ))
        fi
      done
      if [ "${wave_ok}" -gt 0 ]; then
        waves=$(( waves + 1 ))
        printf '%s\n' "${waves}" > "${wave_file}"
      fi
    else
      if [ -f "${COMPOSE_FILE}" ] && command -v docker >/dev/null 2>&1 && [ "${#targets[@]}" -gt 0 ]; then
        local redis_keys=()
        local code
        for code in "${targets[@]}"; do
          redis_keys+=("cl:route:${code}")
        done
        if docker compose -f "${COMPOSE_FILE}" exec -T redis redis-cli DEL "${redis_keys[@]}" >/dev/null 2>&1; then
          waves=$(( waves + 1 ))
          printf '%s\n' "${waves}" > "${wave_file}"
        fi
      fi
    fi
  done
}

capture_docker_stats_snapshot() {
  local stats_file="$1"
  local delay_sec="$2"

  sleep "${delay_sec}"

  if [ ! -f "${COMPOSE_FILE}" ] || ! command -v docker >/dev/null 2>&1; then
    return 0
  fi

  local cids=()
  local map_lines=()
  local svc cid
  for svc in app mysql redis; do
    cid="$(docker compose -f "${COMPOSE_FILE}" ps -q "${svc}" 2>/dev/null | head -n 1 || true)"
    if [ -n "${cid}" ]; then
      cids+=("${cid}")
      map_lines+=("${cid:0:12}|${svc}")
    fi
  done

  if [ "${#cids[@]}" -eq 0 ]; then
    return 0
  fi

  local raw_stats
  raw_stats="$(docker stats --no-stream --format '{{.ID}}|{{.Name}}|{{.CPUPerc}}|{{.MemUsage}}|{{.MemPerc}}' "${cids[@]}" 2>/dev/null || true)"
  if [ -z "${raw_stats}" ]; then
    return 0
  fi

  : > "${stats_file}"
  while IFS='|' read -r id name cpu mem_usage mem_perc; do
    [ -z "${id}" ] && continue
    local short_id="${id:0:12}"
    local resolved_svc="${name}"
    local entry
    for entry in "${map_lines[@]}"; do
      if [ "${entry%%|*}" = "${short_id}" ]; then
        resolved_svc="${entry#*|}"
        break
      fi
    done
    printf '%s|%s|%s|%s|%s\n' "${resolved_svc}" "${name}" "${cpu}" "${mem_usage}" "${mem_perc}" >> "${stats_file}"
  done <<< "${raw_stats}"
}

calc_rate() {
  local before="$1"
  local after="$2"
  local duration="$3"
  if ! is_uint "${before}" || ! is_uint "${after}"; then
    printf 'N/A'
    return 0
  fi
  awk -v b="${before}" -v a="${after}" -v d="${duration}" 'BEGIN {
    diff = a - b;
    if (diff < 0) diff = 0;
    printf "%.2f", diff / d;
  }'
}

calc_delta() {
  local before="$1"
  local after="$2"
  if ! is_number "${before}" || ! is_number "${after}"; then
    printf 'N/A'
    return 0
  fi
  awk -v b="${before}" -v a="${after}" 'BEGIN {
    diff = a - b;
    if (diff < 0) diff = 0;
    printf "%.0f", diff;
  }'
}

calc_hit_rate() {
  local hit="$1"
  shift
  if ! is_uint "${hit}"; then
    printf 'N/A'
    return 0
  fi
  local total="${hit}"
  local val
  for val in "$@"; do
    if ! is_uint "${val}"; then
      printf 'N/A'
      return 0
    fi
    total=$(( total + val ))
  done
  if [ "${total}" -eq 0 ]; then
    printf 'N/A'
    return 0
  fi
  awk -v h="${hit}" -v t="${total}" 'BEGIN { printf "%.2f%%", (h * 100.0) / t; }'
}

format_tuple() {
  local all_na="true"
  local val
  for val in "$@"; do
    if [ "${val}" != "N/A" ]; then
      all_na="false"
      break
    fi
  done
  if [ "${all_na}" = "true" ]; then
    printf 'N/A'
    return 0
  fi
  local out=""
  for val in "$@"; do
    if [ -z "${out}" ]; then
      out="${val}"
    else
      out="${out} / ${val}"
    fi
  done
  printf '%s' "${out}"
}

parse_wrk_field() {
  local log_file="$1"
  local pattern="$2"
  awk "${pattern}" "${log_file}" | head -n 1
}

parse_status_count() {
  local log_file="$1"
  local key="$2"
  awk -F= -v k="${key}" '$1 == k {print $2; exit}' "${log_file}"
}

SUMMARY_FILE="${OUTPUT_DIR}/summary.md"
STATS_SECTION_FILE="${OUTPUT_DIR}/.stats_section.md"
TELEMETRY_SECTION_FILE="${OUTPUT_DIR}/.telemetry_section.md"
RUN_TIMESTAMP_UTC="$(date -u '+%Y-%m-%d %H:%M:%S UTC')"

: > "${STATS_SECTION_FILE}"
: > "${TELEMETRY_SECTION_FILE}"

{
  printf '# Benchmark Summary\n\n'
  printf -- '- **Timestamp**: %s\n' "${RUN_TIMESTAMP_UTC}"
  printf -- '- **Image Tag**: `%s`\n' "${IMAGE_TAG}"
  printf -- '- **Cache Profile**: `%s`\n' "${CACHE_PROFILE}"
  printf -- '- **Target Base URL**: `%s`\n' "${BASE_URL}"
  printf -- '- **Seeded Short Codes**: `%s` (`HOT_COUNT=%s`)\n' "${CODE_COUNT}" "${HOT_COUNT}"
  printf -- '- **wrk Profile**: threads=`%s`, connections=`%s`, warmup=`%ss`, duration=`%ss`, breakdown_interval=`%ss`\n' \
    "${THREADS}" "${CONNECTIONS}" "${WARMUP}" "${DURATION}" "${BREAKDOWN_INTERVAL}"
  printf -- '- **Scenarios**: `%s`\n\n' "${SCENARIOS}"

  printf '## Throughput, Latency & Storage Load\n\n'
  printf '| Scenario | QPS (req/s) | Avg Latency | P50 | P75 | P90 | P99 | HTTP 302 | HTTP 404 | Unexpected Errors | MySQL QPS | MySQL SELECT/s | MySQL INSERT/s | Redis OPS |\n'
  printf '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n'
} > "${SUMMARY_FILE}"

for raw_scenario in "${SCENARIO_LIST[@]}"; do
  SCENARIO="$(printf '%s' "${raw_scenario}" | tr -d '[:space:]')"
  LUA_SCRIPT="${SCRIPT_DIR}/${SCENARIO}.lua"
  WARMUP_LOG="${OUTPUT_DIR}/${SCENARIO}_warmup.log"
  WRK_LOG="${OUTPUT_DIR}/${SCENARIO}_wrk.log"
  STATS_FILE="${OUTPUT_DIR}/${SCENARIO}_docker_stats.txt"

  echo "=== Scenario: ${SCENARIO} ==="

  if [ "${WARMUP}" -gt 0 ]; then
    echo "[${SCENARIO}] Warmup (${WARMUP}s, -t${THREADS} -c${CONNECTIONS})..."
    SHORT_CODES_FILE="${CODES_FILE}" HOT_COUNT="${HOT_COUNT}" \
      wrk -t"${THREADS}" -c"${CONNECTIONS}" -d"${WARMUP}s" -s "${LUA_SCRIPT}" "${BASE_URL}" \
      > "${WARMUP_LOG}" 2>&1
  else
    echo "[${SCENARIO}] Warmup skipped (--warmup 0)."
  fi

  IFS='|' read -r MYSQL_Q_BEFORE MYSQL_SELECT_BEFORE MYSQL_INSERT_BEFORE <<< "$(get_mysql_counters)"
  REDIS_BEFORE="$(get_redis_commands)"
  METRICS_BEFORE="$(capture_cache_metrics)"
  echo "[${SCENARIO}] Pre-run counters: MySQL Questions=${MYSQL_Q_BEFORE:-N/A}, Com_select=${MYSQL_SELECT_BEFORE:-N/A}, Com_insert=${MYSQL_INSERT_BEFORE:-N/A}, Redis commands=${REDIS_BEFORE:-N/A}"

  STATS_DELAY=$(( DURATION > 2 ? DURATION / 2 : 1 ))
  capture_docker_stats_snapshot "${STATS_FILE}" "${STATS_DELAY}" &
  STATS_PID=$!

  INVALIDATION_WAVES="-"
  if [ "${SCENARIO}" = "breakdown" ]; then
    BREAKDOWN_WAVE_FILE="${OUTPUT_DIR}/.${SCENARIO}_waves.tmp"
    HOT_LINK_IDS=()
    while IFS= read -r lid; do
      [ -n "${lid}" ] && HOT_LINK_IDS+=("${lid}")
    done <<< "$(extract_hot_link_ids)"

    if [ "${#HOT_LINK_IDS[@]}" -gt 0 ] && command -v curl >/dev/null 2>&1; then
      echo "[${SCENARIO}] Starting background invalidator (mode=PATCH /api/tracking-links/{id}/status, interval=${BREAKDOWN_INTERVAL}s, targets=${HOT_LINK_IDS[*]})..."
      run_breakdown_invalidator "patch" "${BREAKDOWN_INTERVAL}" "${BREAKDOWN_WAVE_FILE}" "${HOT_LINK_IDS[@]}" &
      INVALIDATOR_PID=$!
    else
      HOT_SHORT_CODES=()
      while IFS= read -r scode; do
        [ -n "${scode}" ] && HOT_SHORT_CODES+=("${scode}")
      done <<< "$(extract_hot_short_codes)"
      echo "[${SCENARIO}] Starting background invalidator (mode=redis-cli DEL fallback, interval=${BREAKDOWN_INTERVAL}s, targets=${HOT_SHORT_CODES[*]})..."
      run_breakdown_invalidator "redis" "${BREAKDOWN_INTERVAL}" "${BREAKDOWN_WAVE_FILE}" "${HOT_SHORT_CODES[@]}" &
      INVALIDATOR_PID=$!
    fi
  fi

  echo "[${SCENARIO}] Measuring (${DURATION}s, -t${THREADS} -c${CONNECTIONS})..."
  WRK_EXIT=0
  SHORT_CODES_FILE="${CODES_FILE}" HOT_COUNT="${HOT_COUNT}" \
    wrk -t"${THREADS}" -c"${CONNECTIONS}" -d"${DURATION}s" --latency -s "${LUA_SCRIPT}" "${BASE_URL}" \
    > "${WRK_LOG}" 2>&1 || WRK_EXIT=$?

  stop_breakdown_invalidator

  wait "${STATS_PID}" 2>/dev/null || true
  STATS_PID=""

  if [ "${SCENARIO}" = "breakdown" ]; then
    if [ -n "${BREAKDOWN_WAVE_FILE}" ] && [ -f "${BREAKDOWN_WAVE_FILE}" ]; then
      INVALIDATION_WAVES="$(tr -d '[:space:]' < "${BREAKDOWN_WAVE_FILE}")"
      rm -f "${BREAKDOWN_WAVE_FILE}"
      BREAKDOWN_WAVE_FILE=""
    fi
    INVALIDATION_WAVES="${INVALIDATION_WAVES:-0}"
    echo "[${SCENARIO}] Completed invalidation waves: ${INVALIDATION_WAVES}"
  fi

  if [ "${WRK_EXIT}" -ne 0 ]; then
    echo "[${SCENARIO}] wrk exited with code ${WRK_EXIT}. Output:" >&2
    cat "${WRK_LOG}" >&2
    exit "${WRK_EXIT}"
  fi

  IFS='|' read -r MYSQL_Q_AFTER MYSQL_SELECT_AFTER MYSQL_INSERT_AFTER <<< "$(get_mysql_counters)"
  REDIS_AFTER="$(get_redis_commands)"
  METRICS_AFTER="$(capture_cache_metrics)"
  echo "[${SCENARIO}] Post-run counters: MySQL Questions=${MYSQL_Q_AFTER:-N/A}, Com_select=${MYSQL_SELECT_AFTER:-N/A}, Com_insert=${MYSQL_INSERT_AFTER:-N/A}, Redis commands=${REDIS_AFTER:-N/A}"

  MYSQL_QPS="$(calc_rate "${MYSQL_Q_BEFORE}" "${MYSQL_Q_AFTER}" "${DURATION}")"
  MYSQL_SELECT_PS="$(calc_rate "${MYSQL_SELECT_BEFORE}" "${MYSQL_SELECT_AFTER}" "${DURATION}")"
  MYSQL_INSERT_PS="$(calc_rate "${MYSQL_INSERT_BEFORE}" "${MYSQL_INSERT_AFTER}" "${DURATION}")"
  REDIS_OPS="$(calc_rate "${REDIS_BEFORE}" "${REDIS_AFTER}" "${DURATION}")"

  IFS='|' read -r \
    B_L1_HIT B_L1_MISS B_L1_BYPASS \
    B_BLOOM_PASS B_BLOOM_REJ B_BLOOM_BYPASS B_BLOOM_NR B_BLOOM_ERR \
    B_L2_HIT B_L2_MISS B_L2_BYPASS B_L2_ERR \
    B_SF_LEADER B_SF_COALESCED B_SF_BYPASS \
    B_LOCK_ACQ B_LOCK_CONT B_LOCK_BYPASS B_LOCK_ERR B_LOCK_FB <<< "${METRICS_BEFORE}"
  IFS='|' read -r \
    A_L1_HIT A_L1_MISS A_L1_BYPASS \
    A_BLOOM_PASS A_BLOOM_REJ A_BLOOM_BYPASS A_BLOOM_NR A_BLOOM_ERR \
    A_L2_HIT A_L2_MISS A_L2_BYPASS A_L2_ERR \
    A_SF_LEADER A_SF_COALESCED A_SF_BYPASS \
    A_LOCK_ACQ A_LOCK_CONT A_LOCK_BYPASS A_LOCK_ERR A_LOCK_FB <<< "${METRICS_AFTER}"

  D_L1_HIT="$(calc_delta "${B_L1_HIT}" "${A_L1_HIT}")"
  D_L1_MISS="$(calc_delta "${B_L1_MISS}" "${A_L1_MISS}")"
  D_L1_BYPASS="$(calc_delta "${B_L1_BYPASS}" "${A_L1_BYPASS}")"

  D_BLOOM_PASS="$(calc_delta "${B_BLOOM_PASS}" "${A_BLOOM_PASS}")"
  D_BLOOM_REJ="$(calc_delta "${B_BLOOM_REJ}" "${A_BLOOM_REJ}")"
  D_BLOOM_BYPASS="$(calc_delta "${B_BLOOM_BYPASS}" "${A_BLOOM_BYPASS}")"
  D_BLOOM_NR="$(calc_delta "${B_BLOOM_NR}" "${A_BLOOM_NR}")"
  D_BLOOM_ERR="$(calc_delta "${B_BLOOM_ERR}" "${A_BLOOM_ERR}")"

  D_L2_HIT="$(calc_delta "${B_L2_HIT}" "${A_L2_HIT}")"
  D_L2_MISS="$(calc_delta "${B_L2_MISS}" "${A_L2_MISS}")"
  D_L2_BYPASS="$(calc_delta "${B_L2_BYPASS}" "${A_L2_BYPASS}")"
  D_L2_ERR="$(calc_delta "${B_L2_ERR}" "${A_L2_ERR}")"

  D_SF_LEADER="$(calc_delta "${B_SF_LEADER}" "${A_SF_LEADER}")"
  D_SF_COALESCED="$(calc_delta "${B_SF_COALESCED}" "${A_SF_COALESCED}")"
  D_SF_BYPASS="$(calc_delta "${B_SF_BYPASS}" "${A_SF_BYPASS}")"

  D_LOCK_ACQ="$(calc_delta "${B_LOCK_ACQ}" "${A_LOCK_ACQ}")"
  D_LOCK_CONT="$(calc_delta "${B_LOCK_CONT}" "${A_LOCK_CONT}")"
  D_LOCK_BYPASS="$(calc_delta "${B_LOCK_BYPASS}" "${A_LOCK_BYPASS}")"
  D_LOCK_ERR="$(calc_delta "${B_LOCK_ERR}" "${A_LOCK_ERR}")"
  D_LOCK_FB="$(calc_delta "${B_LOCK_FB}" "${A_LOCK_FB}")"

  L1_HIT_RATE="$(calc_hit_rate "${D_L1_HIT}" "${D_L1_MISS}")"
  L2_HIT_RATE="$(calc_hit_rate "${D_L2_HIT}" "${D_L2_MISS}" "${D_L2_ERR}")"

  L1_SUMMARY="$(format_tuple "${D_L1_HIT}" "${D_L1_MISS}" "${D_L1_BYPASS}")"
  BLOOM_SUMMARY="$(format_tuple "${D_BLOOM_PASS}" "${D_BLOOM_REJ}" "${D_BLOOM_BYPASS}" "${D_BLOOM_NR}" "${D_BLOOM_ERR}")"
  L2_SUMMARY="$(format_tuple "${D_L2_HIT}" "${D_L2_MISS}" "${D_L2_BYPASS}" "${D_L2_ERR}")"
  SF_SUMMARY="$(format_tuple "${D_SF_LEADER}" "${D_SF_COALESCED}" "${D_SF_BYPASS}")"
  LOCK_SUMMARY="$(format_tuple "${D_LOCK_ACQ}" "${D_LOCK_CONT}" "${D_LOCK_BYPASS}" "${D_LOCK_ERR}" "${D_LOCK_FB}")"

  QPS="$(parse_wrk_field "${WRK_LOG}" '/^Requests\/sec:/ {print $2; exit}')"
  AVG_LAT="$(parse_wrk_field "${WRK_LOG}" '$1 == "Latency" {print $2; exit}')"
  P50="$(parse_wrk_field "${WRK_LOG}" '/Latency Distribution/{f=1; next} f && $1 == "50%" {print $2; exit}')"
  P75="$(parse_wrk_field "${WRK_LOG}" '/Latency Distribution/{f=1; next} f && $1 == "75%" {print $2; exit}')"
  P90="$(parse_wrk_field "${WRK_LOG}" '/Latency Distribution/{f=1; next} f && $1 == "90%" {print $2; exit}')"
  P99="$(parse_wrk_field "${WRK_LOG}" '/Latency Distribution/{f=1; next} f && $1 == "99%" {print $2; exit}')"

  CNT_302="$(parse_status_count "${WRK_LOG}" "STATUS_302")"
  CNT_404="$(parse_status_count "${WRK_LOG}" "STATUS_404")"
  CNT_410="$(parse_status_count "${WRK_LOG}" "STATUS_410")"
  CNT_5XX="$(parse_status_count "${WRK_LOG}" "STATUS_5XX")"
  CNT_OTHER="$(parse_status_count "${WRK_LOG}" "STATUS_OTHER")"

  CNT_302="${CNT_302:-0}"
  CNT_404="${CNT_404:-0}"
  CNT_410="${CNT_410:-0}"
  CNT_5XX="${CNT_5XX:-0}"
  CNT_OTHER="${CNT_OTHER:-0}"

  SOCKET_ERR_SUM="$(awk '/Socket errors:/ {
    s = 0;
    for (i = 1; i <= NF; i++) {
      if ($i == "connect" || $i == "read" || $i == "write" || $i == "timeout") {
        v = $(i + 1);
        gsub(/,/, "", v);
        s += v + 0;
      }
    }
    print s;
    exit;
  }' "${WRK_LOG}")"
  SOCKET_ERR_SUM="${SOCKET_ERR_SUM:-0}"

  if [ "${SCENARIO}" = "penetration" ]; then
    UNEXPECTED_ERR=$(( CNT_410 + CNT_5XX + CNT_OTHER + SOCKET_ERR_SUM ))
  else
    UNEXPECTED_ERR=$(( CNT_404 + CNT_410 + CNT_5XX + CNT_OTHER + SOCKET_ERR_SUM ))
  fi

  printf '| `%s` | %s | %s | %s | %s | %s | %s | %s | %s | %s (410:%s, 5xx:%s, other:%s, sock:%s) | %s | %s | %s | %s |\n' \
    "${SCENARIO}" \
    "${QPS:-N/A}" \
    "${AVG_LAT:-N/A}" \
    "${P50:-N/A}" \
    "${P75:-N/A}" \
    "${P90:-N/A}" \
    "${P99:-N/A}" \
    "${CNT_302}" \
    "${CNT_404}" \
    "${UNEXPECTED_ERR}" \
    "${CNT_410}" \
    "${CNT_5XX}" \
    "${CNT_OTHER}" \
    "${SOCKET_ERR_SUM}" \
    "${MYSQL_QPS}" \
    "${MYSQL_SELECT_PS}" \
    "${MYSQL_INSERT_PS}" \
    "${REDIS_OPS}" >> "${SUMMARY_FILE}"

  printf '| `%s` | %s | %s | %s | %s | %s | %s | %s | %s |\n' \
    "${SCENARIO}" \
    "${L1_HIT_RATE}" \
    "${L1_SUMMARY}" \
    "${BLOOM_SUMMARY}" \
    "${L2_HIT_RATE}" \
    "${L2_SUMMARY}" \
    "${SF_SUMMARY}" \
    "${LOCK_SUMMARY}" \
    "${INVALIDATION_WAVES}" >> "${TELEMETRY_SECTION_FILE}"

  {
    printf '### `%s`\n\n' "${SCENARIO}"
    if [ -s "${STATS_FILE}" ]; then
      printf '| Service | Container | CPU %% | Mem Usage / Limit | Mem %% |\n'
      printf '| --- | --- | ---: | ---: | ---: |\n'
      while IFS='|' read -r svc cname cpu mem_usage mem_perc; do
        printf '| `%s` | `%s` | %s | %s | %s |\n' "${svc}" "${cname}" "${cpu}" "${mem_usage}" "${mem_perc}"
      done < "${STATS_FILE}"
      printf '\n'
    else
      printf '_Docker stats snapshot unavailable._\n\n'
    fi
  } >> "${STATS_SECTION_FILE}"
done

{
  printf '\n## Cache & Coalescing Telemetry\n\n'
  printf '| Scenario | L1 Hit Rate | L1 (hit / miss / bypass) | Bloom (pass / rej / bypass / nr / err) | L2 Hit Rate | L2 (hit / miss / bypass / err) | Singleflight (leader / coalesced / bypass) | Dist Lock (acq / cont / bypass / err / fb) | Invalidation Waves |\n'
  printf '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n'
  cat "${TELEMETRY_SECTION_FILE}"
  printf '\n## Container Resource Snapshots (`docker stats --no-stream`)\n\n'
  cat "${STATS_SECTION_FILE}"
  printf '## Notes\n\n'
  printf -- '- For `uniform`, `hotkey`, and `breakdown`, expected HTTP status is `302`; `Unexpected Errors = 404 + 410 + 5xx + other + socket_errors`.\n'
  printf -- '- For `penetration`, expected HTTP statuses are `302` (90%% valid codes) and `404` (10%% synthetic missing codes); `Unexpected Errors = 410 + 5xx + other + socket_errors`.\n'
  printf -- '- During `breakdown`, warmup runs cleanly without invalidation; during measurement only, top `HOT_COUNT` hotspot links are invalidated every `--breakdown-interval` seconds via `PATCH /api/tracking-links/{id}/status` (`{"status":"ACTIVE"}`, evicting both L2 Redis and L1 Caffeine via `AFTER_COMMIT`) when `--meta-file` provides `hotLinks`, or via `redis-cli DEL cl:route:{code}` fallback.\n'
  printf -- '- `MySQL QPS`, `MySQL SELECT/s`, and `MySQL INSERT/s` are computed from `SHOW GLOBAL STATUS` deltas (`Questions`, `Com_select`, `Com_insert`) divided by `--duration`.\n'
  printf -- '- `Redis OPS` is computed from `INFO stats` (`total_commands_processed`) delta divided by `--duration`.\n'
  printf -- '- `Cache & Coalescing Telemetry` reports Micrometer counter deltas from `/actuator/metrics/*`; older images without `/actuator/metrics` gracefully display `N/A`.\n'
} >> "${SUMMARY_FILE}"

rm -f "${STATS_SECTION_FILE}" "${TELEMETRY_SECTION_FILE}"
STATS_SECTION_FILE=""
TELEMETRY_SECTION_FILE=""

echo ""
echo "=== Benchmark Summary (${SUMMARY_FILE}) ==="
cat "${SUMMARY_FILE}"
