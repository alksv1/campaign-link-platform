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
FAULT_DELAY="5"
FAULT_DURATION="15"
COMPOSE_FILE="${SCRIPT_DIR}/docker-compose.bench.yaml"
IMAGE_TAG="unknown"
OUTPUT_DIR="bench-results"

HOT_COUNT_EXPLICIT="false"
if [ -n "${HOT_COUNT+x}" ] && [ -n "${HOT_COUNT}" ]; then
  HOT_COUNT_EXPLICIT="true"
else
  HOT_COUNT="2"
fi
OUTAGE_DEFAULT_HOT_COUNT="50"
HOT_RATIO="${HOT_RATIO:-80}"
MISS_RATIO="${MISS_RATIO:-5}"

INVALIDATOR_PID=""
FAULT_INJECTOR_PID=""
BAN_PURGE_DRILL_PID=""
WRK_PID=""
STATS_PID=""
REDIS_OUTAGE_TARGET_CONTAINER=""
MQ_OUTAGE_TARGET_CONTAINER=""
STATS_SECTION_FILE=""
TELEMETRY_SECTION_FILE=""
RESILIENCE_SECTION_FILE=""
STATS_PIPELINE_SECTION_FILE=""
HOTKEY_SECTION_FILE=""
FAULT_TIMELINE_SECTION_FILE=""
MQ_FAULT_TIMELINE_SECTION_FILE=""
BAN_PURGE_SECTION_FILE=""
BREAKDOWN_WAVE_FILE=""
FAULT_LOG_FILE=""
BAN_PURGE_LOG_FILE=""
BENCH_EXIT_CODE=0
FAILED_DRILLS=()

usage() {
  cat <<'EOF'
Usage: run_bench.sh [options]

Options:
  --base-url <url>             Target app base URL (default: http://127.0.0.1:8080)
  --codes-file <path>          Path to seeded short codes file (default: short_codes.txt)
  --meta-file <path>           Optional path to seed_meta.json with campaign_id and hotLinks
  --cache-profile <name>       Cache/stats profile label recorded in summary report (default: default)
  --scenarios <list>           Comma-separated scenarios: uniform,hotkey,zipf,penetration,breakdown,redis-outage,mq-outage,ban-purge
                               (default: uniform,hotkey)
  --threads <n>                wrk threads (default: 4; penetration and redis-outage use one per connection)
  --connections <n>            wrk concurrent connections (default: 100)
  --warmup <sec>               Warmup duration in seconds (default: 10)
  --duration <sec>             Formal sampling duration in seconds (default: 30; >=35s recommended for outage drills)
  --breakdown-interval <sec>   Seconds between hotspot invalidation waves during breakdown (default: 2)
  --fault-delay <sec>          Seconds into outage measurement before pausing target container (default: 5)
  --fault-duration <sec>       Seconds target container remains paused before unpausing (default: 15)
  --compose-file <path>        Docker Compose file for MySQL/Redis/RocketMQ/app metrics
                               (default: scripts/bench/docker-compose.bench.yaml)
  --image-tag <tag>            Image tag label recorded in summary report (default: unknown)
  --output-dir <dir>           Directory for raw logs and summary.md (default: bench-results)
  --hot-count <n>              Number of hot short codes (default: 2; 50 for redis-outage unless explicitly set)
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
    --fault-delay)
      FAULT_DELAY="$2"
      shift 2
      ;;
    --fault-duration)
      FAULT_DURATION="$2"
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
      HOT_COUNT_EXPLICIT="true"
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

resolve_lua_script() {
  local scenario="$1"
  case "${scenario}" in
    redis-outage)
      printf '%s/redis_outage.lua' "${SCRIPT_DIR}"
      ;;
    mq-outage)
      printf '%s/uniform.lua' "${SCRIPT_DIR}"
      ;;
    ban-purge)
      printf '%s/ban_purge.lua' "${SCRIPT_DIR}"
      ;;
    *)
      printf '%s/%s.lua' "${SCRIPT_DIR}" "${scenario}"
      ;;
  esac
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

if ! is_uint "${FAULT_DELAY}" || [ "${FAULT_DELAY}" -lt 1 ]; then
  echo "Error: --fault-delay must be a positive integer (got: ${FAULT_DELAY})." >&2
  exit 1
fi

if ! is_uint "${FAULT_DURATION}" || [ "${FAULT_DURATION}" -lt 1 ]; then
  echo "Error: --fault-duration must be a positive integer (got: ${FAULT_DURATION})." >&2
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

HAS_REDIS_OUTAGE="false"
HAS_MQ_OUTAGE="false"
HAS_BAN_PURGE="false"
for raw_scenario in "${SCENARIO_LIST[@]}"; do
  scenario="$(printf '%s' "${raw_scenario}" | tr -d '[:space:]')"
  case "${scenario}" in
    uniform|hotkey|zipf|penetration|breakdown) ;;
    redis-outage)
      HAS_REDIS_OUTAGE="true"
      ;;
    mq-outage)
      HAS_MQ_OUTAGE="true"
      ;;
    ban-purge)
      HAS_BAN_PURGE="true"
      ;;
    *)
      echo "Error: unsupported scenario '${scenario}'. Allowed: uniform, hotkey, zipf, penetration, breakdown, redis-outage, mq-outage, ban-purge." >&2
      exit 1
      ;;
  esac
  lua_path="$(resolve_lua_script "${scenario}")"
  if [ ! -f "${lua_path}" ]; then
    echo "Error: Lua script not found: ${lua_path}" >&2
    exit 1
  fi
done

mkdir -p "${OUTPUT_DIR}"

inspect_container_paused() {
  local cid="$1"
  if [ -z "${cid}" ] || ! command -v docker >/dev/null 2>&1; then
    printf ''
    return 0
  fi
  docker inspect -f '{{.State.Paused}}' "${cid}" 2>/dev/null | tr -d '\r[:space:]' || true
}

ensure_container_unpaused() {
  local cid="$1"
  if [ -z "${cid}" ] || ! command -v docker >/dev/null 2>&1; then
    return 0
  fi
  local paused
  paused="$(inspect_container_paused "${cid}")"
  if [ "${paused}" = "true" ] || [ -z "${paused}" ]; then
    docker unpause "${cid}" >/dev/null 2>&1 || true
  fi
}

stop_breakdown_invalidator() {
  if [ -n "${INVALIDATOR_PID}" ]; then
    kill "${INVALIDATOR_PID}" 2>/dev/null || true
    wait "${INVALIDATOR_PID}" 2>/dev/null || true
    INVALIDATOR_PID=""
  fi
}

stop_fault_injector() {
  if [ -n "${FAULT_INJECTOR_PID}" ]; then
    kill "${FAULT_INJECTOR_PID}" 2>/dev/null || true
    wait "${FAULT_INJECTOR_PID}" 2>/dev/null || true
    FAULT_INJECTOR_PID=""
  fi
  if [ -n "${REDIS_OUTAGE_TARGET_CONTAINER}" ]; then
    ensure_container_unpaused "${REDIS_OUTAGE_TARGET_CONTAINER}"
  fi
  if [ -n "${MQ_OUTAGE_TARGET_CONTAINER}" ]; then
    ensure_container_unpaused "${MQ_OUTAGE_TARGET_CONTAINER}"
  fi
}

cleanup() {
  local exit_code=$?
  if [ -n "${WRK_PID}" ]; then
    kill "${WRK_PID}" 2>/dev/null || true
    wait "${WRK_PID}" 2>/dev/null || true
    WRK_PID=""
  fi
  if [ -n "${BAN_PURGE_DRILL_PID}" ]; then
    kill "${BAN_PURGE_DRILL_PID}" 2>/dev/null || true
    wait "${BAN_PURGE_DRILL_PID}" 2>/dev/null || true
    BAN_PURGE_DRILL_PID=""
  fi
  stop_breakdown_invalidator
  stop_fault_injector
  REDIS_OUTAGE_TARGET_CONTAINER=""
  MQ_OUTAGE_TARGET_CONTAINER=""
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
  if [ -n "${RESILIENCE_SECTION_FILE}" ]; then
    rm -f "${RESILIENCE_SECTION_FILE}"
  fi
  if [ -n "${STATS_PIPELINE_SECTION_FILE}" ]; then
    rm -f "${STATS_PIPELINE_SECTION_FILE}"
  fi
  if [ -n "${HOTKEY_SECTION_FILE}" ]; then
    rm -f "${HOTKEY_SECTION_FILE}"
  fi
  if [ -n "${FAULT_TIMELINE_SECTION_FILE}" ]; then
    rm -f "${FAULT_TIMELINE_SECTION_FILE}"
  fi
  if [ -n "${MQ_FAULT_TIMELINE_SECTION_FILE}" ]; then
    rm -f "${MQ_FAULT_TIMELINE_SECTION_FILE}"
  fi
  if [ -n "${BAN_PURGE_SECTION_FILE}" ]; then
    rm -f "${BAN_PURGE_SECTION_FILE}"
  fi
  if [ -n "${BREAKDOWN_WAVE_FILE}" ]; then
    rm -f "${BREAKDOWN_WAVE_FILE}"
  fi
  if [ -n "${FAULT_LOG_FILE}" ]; then
    rm -f "${FAULT_LOG_FILE}"
  fi
  if [ -n "${BAN_PURGE_LOG_FILE}" ]; then
    rm -f "${BAN_PURGE_LOG_FILE}"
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

get_redis_container_id() {
  if [ ! -f "${COMPOSE_FILE}" ] || ! command -v docker >/dev/null 2>&1; then
    printf ''
    return 0
  fi
  docker compose -f "${COMPOSE_FILE}" ps -q redis 2>/dev/null | head -n 1 | tr -d '\r[:space:]' || true
}

get_rocketmq_broker_container_id() {
  if [ ! -f "${COMPOSE_FILE}" ] || ! command -v docker >/dev/null 2>&1; then
    printf ''
    return 0
  fi
  docker compose -f "${COMPOSE_FILE}" --profile rocketmq ps -q rocketmq-broker 2>/dev/null | head -n 1 | tr -d '\r[:space:]' || true
}

extract_campaign_id() {
  if [ -z "${META_FILE}" ] || [ ! -f "${META_FILE}" ]; then
    printf ''
    return 0
  fi
  if command -v jq >/dev/null 2>&1; then
    jq -r '.campaign_id // empty' "${META_FILE}" 2>/dev/null | tr -d '\r[:space:]' || true
    return 0
  fi
  if [ -n "${PYTHON_BIN}" ]; then
    "${PYTHON_BIN}" -c '
import json, sys
try:
    with open(sys.argv[1], "r", encoding="utf-8") as fh:
        data = json.load(fh)
    cid = data.get("campaign_id")
    if cid is not None:
        print(int(cid))
except Exception:
    pass
' "${META_FILE}" 2>/dev/null | tr -d '\r[:space:]' || true
  fi
}

query_campaign_total_clicks() {
  local campaign_id="$1"
  if [ -z "${campaign_id}" ] || ! command -v curl >/dev/null 2>&1; then
    printf ''
    return 0
  fi
  local base="${BASE_URL%/}"
  local payload
  payload="$(curl -fsS --connect-timeout 2 --max-time 5 "${base}/api/campaigns/${campaign_id}/stats" 2>/dev/null || true)"
  if [ -z "${payload}" ]; then
    printf ''
    return 0
  fi
  if command -v jq >/dev/null 2>&1; then
    printf '%s' "${payload}" | jq -r '.totalClicks // empty' 2>/dev/null | tr -d '\r[:space:]' || true
    return 0
  fi
  if [ -n "${PYTHON_BIN}" ]; then
    "${PYTHON_BIN}" -c '
import json, sys
try:
    data = json.loads(sys.stdin.read())
    val = data.get("totalClicks")
    if val is not None:
        print(int(val))
except Exception:
    pass
' <<< "${payload}" 2>/dev/null | tr -d '\r[:space:]' || true
  fi
}

get_redis_commands() {
  if [ ! -f "${COMPOSE_FILE}" ] || ! command -v docker >/dev/null 2>&1; then
    printf ''
    return 0
  fi
  local redis_cid
  redis_cid="$(get_redis_container_id)"
  if [ -n "${redis_cid}" ]; then
    local paused
    paused="$(docker inspect -f '{{.State.Paused}}' "${redis_cid}" 2>/dev/null | tr -d '\r[:space:]' || true)"
    if [ "${paused}" = "true" ]; then
      printf ''
      return 0
    fi
  fi

  local raw=""
  if command -v timeout >/dev/null 2>&1; then
    raw="$(timeout 5 docker compose -f "${COMPOSE_FILE}" exec -T redis redis-cli INFO stats 2>/dev/null || true)"
  else
    raw="$(docker compose -f "${COMPOSE_FILE}" exec -T redis redis-cli INFO stats 2>/dev/null || true)"
  fi
  printf '%s\n' "${raw}" | tr -d '\r' | awk -F: '$1 == "total_commands_processed" {print $2; exit}' || true
}

extract_hot_link_pairs() {
  if [ -z "${META_FILE}" ] || [ ! -f "${META_FILE}" ]; then
    return 0
  fi
  if command -v jq >/dev/null 2>&1; then
    jq -r \
      '(.hotLinks // []) | map(select(type == "object" and (.id != null) and (.shortCode != null) and ((.shortCode | tostring | length) > 0))) | .[] | "\(.id)|\(.shortCode)"' \
      "${META_FILE}" 2>/dev/null | tr -d '\r' || true
    return 0
  fi
  if [ -n "${PYTHON_BIN}" ]; then
    "${PYTHON_BIN}" -c '
import json, sys
path = sys.argv[1]
try:
    with open(path, "r", encoding="utf-8") as fh:
        data = json.load(fh)
    for item in (data.get("hotLinks") or []):
        if isinstance(item, dict) and item.get("id") is not None and item.get("shortCode"):
            code = str(item["shortCode"]).strip()
            link_id = int(item["id"])
            if code:
                print(f"{link_id}|{code}")
except Exception:
    pass
' "${META_FILE}" 2>/dev/null | tr -d '\r' || true
  fi
}

resolve_breakdown_hot_link_ids() {
  local limit="${1:-${HOT_COUNT}}"
  local expected_codes=()
  local code
  while IFS= read -r code; do
    [ -n "${code}" ] && expected_codes+=("${code}")
  done <<< "$(extract_hot_short_codes "${limit}")"

  local expected_total="${#expected_codes[@]}"
  if [ "${expected_total}" -lt "${limit}" ]; then
    echo "Error: [breakdown] codes file '${CODES_FILE}' has only ${expected_total} code(s), fewer than requested --hot-count ${limit}." >&2
    return 1
  fi

  local meta_pairs=()
  local pair
  while IFS= read -r pair; do
    [ -n "${pair}" ] && meta_pairs+=("${pair}")
  done <<< "$(extract_hot_link_pairs)"

  local resolved_ids=()
  local missing_codes=()
  local mid mcode matched
  for code in "${expected_codes[@]}"; do
    matched=""
    for pair in "${meta_pairs[@]}"; do
      mid="${pair%%|*}"
      mcode="${pair#*|}"
      if [ "${mcode}" = "${code}" ] && is_uint "${mid}"; then
        matched="${mid}"
        break
      fi
    done
    if [ -n "${matched}" ]; then
      resolved_ids+=("${matched}")
    else
      missing_codes+=("${code}")
    fi
  done

  if [ "${#missing_codes[@]}" -gt 0 ]; then
    echo "Error: [breakdown] --meta-file '${META_FILE}' hotLinks covers only ${#resolved_ids[@]}/${expected_total} requested --hot-count codes from '${CODES_FILE}' (first missing/mismatched code: '${missing_codes[0]}'). Re-seed with --hot-meta-count >= ${expected_total} or lower --hot-count." >&2
    return 1
  fi

  printf '%s\n' "${resolved_ids[@]}"
}

extract_hot_short_codes() {
  local limit="${1:-${HOT_COUNT}}"
  tr -d '\r' < "${CODES_FILE}" | awk -v n="${limit}" '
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

warm_hot_codes_only() {
  local limit="$1"
  local warmup_log="$2"
  local base="${BASE_URL%/}"
  local hot_codes=()
  local code

  while IFS= read -r code; do
    [ -n "${code}" ] && hot_codes+=("${code}")
  done <<< "$(extract_hot_short_codes "${limit}")"

  local total="${#hot_codes[@]}"
  if [ "${total}" -eq 0 ]; then
    printf 'Targeted hot-set warmup skipped: no codes available.\n' > "${warmup_log}"
    return 0
  fi

  local ok_302=0
  local other_cnt=0
  if command -v curl >/dev/null 2>&1; then
    local batch_urls=()
    local status_line
    for code in "${hot_codes[@]}"; do
      batch_urls+=("${base}/r/${code}")
      if [ "${#batch_urls[@]}" -ge 50 ]; then
        while IFS= read -r status_line; do
          [ -z "${status_line}" ] && continue
          if [ "${status_line}" = "302" ]; then
            ok_302=$(( ok_302 + 1 ))
          else
            other_cnt=$(( other_cnt + 1 ))
          fi
        done <<< "$(curl -sS -o /dev/null -w '%{http_code}\n' \
          --connect-timeout 2 --max-time 10 \
          -A "CampaignLink-Bench-RedisOutage-Warmup/1.0" \
          "${batch_urls[@]}" 2>/dev/null || true)"
        batch_urls=()
      fi
    done
    if [ "${#batch_urls[@]}" -gt 0 ]; then
      while IFS= read -r status_line; do
        [ -z "${status_line}" ] && continue
        if [ "${status_line}" = "302" ]; then
          ok_302=$(( ok_302 + 1 ))
        else
          other_cnt=$(( other_cnt + 1 ))
        fi
      done <<< "$(curl -sS -o /dev/null -w '%{http_code}\n' \
        --connect-timeout 2 --max-time 10 \
        -A "CampaignLink-Bench-RedisOutage-Warmup/1.0" \
        "${batch_urls[@]}" 2>/dev/null || true)"
    fi
  elif [ -n "${PYTHON_BIN}" ]; then
    local py_out
    py_out="$("${PYTHON_BIN}" -c '
import sys, urllib.request, urllib.error

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None

opener = urllib.request.build_opener(NoRedirect)
base = sys.argv[1]
codes = sys.argv[2:]
ok = 0
other = 0
for c in codes:
    req = urllib.request.Request(f"{base}/r/{c}", headers={"User-Agent": "CampaignLink-Bench-RedisOutage-Warmup/1.0"})
    try:
        resp = opener.open(req, timeout=5)
        code = resp.getcode()
    except urllib.error.HTTPError as e:
        code = e.code
    except Exception:
        code = 0
    if code == 302:
        ok += 1
    else:
        other += 1
print(f"{ok}|{other}")
' "${base}" "${hot_codes[@]}" 2>/dev/null || true)"
    IFS='|' read -r ok_302 other_cnt <<< "${py_out:-0|0}"
    ok_302="${ok_302:-0}"
    other_cnt="${other_cnt:-0}"
  fi

  {
    printf 'Targeted hot-set warmup (L1 hot set only; cold tail untouched)\n'
    printf 'HOT_COUNT=%s\n' "${total}"
    printf 'WARMED_302=%s\n' "${ok_302}"
    printf 'WARMED_OTHER=%s\n' "${other_cnt}"
  } > "${warmup_log}"

  echo "[redis-outage] Targeted hot-set warmup complete: ${ok_302}/${total} hot codes returned HTTP 302 (other=${other_cnt}; cold tail untouched)."
}

compute_fault_schedule() {
  local duration="$1"
  local req_delay="$2"
  local req_fault="$3"
  local eff_delay="${req_delay}"
  local eff_fault="${req_fault}"
  local clamped="false"

  if [ $(( req_delay + req_fault )) -ge "${duration}" ]; then
    clamped="true"
    if [ "${duration}" -ge 3 ]; then
      local min_recovery=1
      if [ "${duration}" -ge 9 ]; then
        min_recovery=$(( duration / 3 ))
      fi
      local budget=$(( duration - min_recovery ))
      if [ "${eff_delay}" -ge "${budget}" ]; then
        eff_delay=$(( budget / 3 ))
        if [ "${eff_delay}" -lt 1 ]; then
          eff_delay=1
        fi
      fi
      eff_fault=$(( budget - eff_delay ))
      if [ "${eff_fault}" -lt 1 ]; then
        eff_fault=1
      fi
    elif [ "${duration}" -eq 2 ]; then
      eff_delay=1
      eff_fault=1
    else
      eff_delay=0
      eff_fault=1
    fi
  fi

  local eff_recovery=$(( duration - eff_delay - eff_fault ))
  if [ "${eff_recovery}" -lt 0 ]; then
    eff_recovery=0
  fi

  printf '%s|%s|%s|%s' "${eff_delay}" "${eff_fault}" "${eff_recovery}" "${clamped}"
}

run_container_fault_injector() {
  local target_cid="$1"
  local delay_sec="$2"
  local fault_sec="$3"
  local log_file="$4"
  local scenario_label="${5:-redis-outage}"
  local sleep_pid=""
  local is_paused="false"

  set +e
  trap '
    if [ -n "${sleep_pid}" ]; then
      kill "${sleep_pid}" 2>/dev/null || true
    fi
    if [ "${is_paused}" = "true" ]; then
      docker unpause "${target_cid}" >/dev/null 2>&1 || true
      _trap_paused="$(inspect_container_paused "${target_cid}")"
      printf "UNPAUSE_UTC=%s\nUNPAUSE_EPOCH=%s\nUNPAUSE_STATUS=trap_recovered (paused=%s)\n" \
        "$(date -u "+%Y-%m-%d %H:%M:%S UTC")" "$(date -u "+%s")" "${_trap_paused:-unknown}" >> "${log_file}"
    fi
    exit 1
  ' TERM INT

  : > "${log_file}"

  if [ "${delay_sec}" -gt 0 ]; then
    sleep "${delay_sec}" &
    sleep_pid=$!
    wait "${sleep_pid}" 2>/dev/null || exit 1
    sleep_pid=""
  fi

  local pause_utc pause_epoch paused_state
  pause_utc="$(date -u '+%Y-%m-%d %H:%M:%S UTC')"
  pause_epoch="$(date -u '+%s')"
  if docker pause "${target_cid}" >/dev/null 2>&1; then
    paused_state="$(inspect_container_paused "${target_cid}")"
    if [ "${paused_state}" = "true" ]; then
      is_paused="true"
      printf 'PAUSE_UTC=%s\nPAUSE_EPOCH=%s\nPAUSE_STATUS=ok (paused=true)\n' "${pause_utc}" "${pause_epoch}" >> "${log_file}"
      echo "[${scenario_label}] Fault injected at ${pause_utc}: docker pause ${target_cid} verified (State.Paused=true; holding for ${fault_sec}s)..."
    else
      printf 'PAUSE_UTC=%s\nPAUSE_EPOCH=%s\nPAUSE_STATUS=failed (state_paused=%s)\n' "${pause_utc}" "${pause_epoch}" "${paused_state:-unknown}" >> "${log_file}"
      echo "[${scenario_label}] Error: docker pause ${target_cid} exited 0 but State.Paused='${paused_state:-unknown}' (expected true) at ${pause_utc}." >&2
      if [ -z "${paused_state}" ]; then
        docker unpause "${target_cid}" >/dev/null 2>&1 || true
      fi
      exit 1
    fi
  else
    printf 'PAUSE_UTC=%s\nPAUSE_EPOCH=%s\nPAUSE_STATUS=failed (pause_cmd_error)\n' "${pause_utc}" "${pause_epoch}" >> "${log_file}"
    echo "[${scenario_label}] Error: docker pause ${target_cid} failed at ${pause_utc}." >&2
    exit 1
  fi

  if [ "${fault_sec}" -gt 0 ]; then
    sleep "${fault_sec}" &
    sleep_pid=$!
    wait "${sleep_pid}" 2>/dev/null
    local wait_rc=$?
    sleep_pid=""
    if [ "${wait_rc}" -ne 0 ]; then
      if [ "${is_paused}" = "true" ]; then
        docker unpause "${target_cid}" >/dev/null 2>&1 || true
        is_paused="false"
        paused_state="$(inspect_container_paused "${target_cid}")"
        printf 'UNPAUSE_UTC=%s\nUNPAUSE_EPOCH=%s\nUNPAUSE_STATUS=interrupted_recovered (paused=%s)\n' \
          "$(date -u '+%Y-%m-%d %H:%M:%S UTC')" "$(date -u '+%s')" "${paused_state:-unknown}" >> "${log_file}"
      fi
      exit 1
    fi
  fi

  local unpause_utc unpause_epoch
  unpause_utc="$(date -u '+%Y-%m-%d %H:%M:%S UTC')"
  unpause_epoch="$(date -u '+%s')"
  if docker unpause "${target_cid}" >/dev/null 2>&1; then
    paused_state="$(inspect_container_paused "${target_cid}")"
    if [ "${paused_state}" = "false" ]; then
      is_paused="false"
      printf 'UNPAUSE_UTC=%s\nUNPAUSE_EPOCH=%s\nUNPAUSE_STATUS=ok (paused=false)\n' "${unpause_utc}" "${unpause_epoch}" >> "${log_file}"
      echo "[${scenario_label}] Fault cleared at ${unpause_utc}: docker unpause ${target_cid} verified (State.Paused=false)."
      exit 0
    else
      printf 'UNPAUSE_UTC=%s\nUNPAUSE_EPOCH=%s\nUNPAUSE_STATUS=failed (state_paused=%s)\n' "${unpause_utc}" "${unpause_epoch}" "${paused_state:-unknown}" >> "${log_file}"
      echo "[${scenario_label}] Error: docker unpause ${target_cid} exited 0 but State.Paused='${paused_state:-unknown}' (expected false) at ${unpause_utc}." >&2
      exit 1
    fi
  else
    printf 'UNPAUSE_UTC=%s\nUNPAUSE_EPOCH=%s\nUNPAUSE_STATUS=failed (unpause_cmd_error)\n' "${unpause_utc}" "${unpause_epoch}" >> "${log_file}"
    echo "[${scenario_label}] Error: docker unpause ${target_cid} returned non-zero at ${unpause_utc}." >&2
    exit 1
  fi
}

parse_metric_json_value() {
  local payload="$1"
  if [ -z "${payload}" ]; then
    printf ''
    return 0
  fi
  if command -v jq >/dev/null 2>&1; then
    printf '%s' "${payload}" | jq -r \
      '(.measurements // [] | map(select(.statistic == "COUNT" and .value != null) | .value)[0] // .[0].value // empty)' \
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
  shift
  if ! command -v curl >/dev/null 2>&1; then
    printf ''
    return 0
  fi
  local base="${BASE_URL%/}"
  local url="${base}/actuator/metrics/${metric_name}"
  local sep="?"
  local tag
  for tag in "$@"; do
    if [ -n "${tag}" ]; then
      url="${url}${sep}tag=${tag}"
      sep="&"
    fi
  done
  local payload
  payload="$(curl -fsS --connect-timeout 2 --max-time 3 "${url}" 2>/dev/null || true)"
  if [ -z "${payload}" ]; then
    printf ''
    return 0
  fi
  parse_metric_json_value "${payload}"
}

capture_cache_metrics() {
  local l1_hit l1_stale_hit l1_miss l1_bypass
  local bloom_passed bloom_rejected bloom_bypass bloom_not_ready bloom_cb_open bloom_error
  local l2_hit l2_miss l2_bypass l2_error
  local sf_leader sf_coalesced sf_bypass
  local lock_acquired lock_contended lock_bypass lock_error lock_fallback

  l1_hit="$(query_actuator_metric "campaignlink.cache.l1.requests" "result:hit")"
  l1_stale_hit="$(query_actuator_metric "campaignlink.cache.l1.requests" "result:stale_hit")"
  l1_miss="$(query_actuator_metric "campaignlink.cache.l1.requests" "result:miss")"
  l1_bypass="$(query_actuator_metric "campaignlink.cache.l1.requests" "result:bypass")"

  bloom_passed="$(query_actuator_metric "campaignlink.cache.bloom.requests" "result:passed")"
  bloom_rejected="$(query_actuator_metric "campaignlink.cache.bloom.requests" "result:rejected")"
  bloom_bypass="$(query_actuator_metric "campaignlink.cache.bloom.requests" "result:bypass")"
  bloom_not_ready="$(query_actuator_metric "campaignlink.cache.bloom.requests" "result:not_ready")"
  bloom_cb_open="$(query_actuator_metric "campaignlink.cache.bloom.requests" "result:circuit_open")"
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
  lock_fallback="$(query_actuator_metric "campaignlink.cache.lock.fallback")"

  printf '%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s' \
    "${l1_hit}" "${l1_stale_hit}" "${l1_miss}" "${l1_bypass}" \
    "${bloom_passed}" "${bloom_rejected}" "${bloom_bypass}" "${bloom_not_ready}" "${bloom_cb_open}" "${bloom_error}" \
    "${l2_hit}" "${l2_miss}" "${l2_bypass}" "${l2_error}" \
    "${sf_leader}" "${sf_coalesced}" "${sf_bypass}" \
    "${lock_acquired}" "${lock_contended}" "${lock_bypass}" "${lock_error}" "${lock_fallback}"
}

capture_resilience_metrics() {
  local ref_ok ref_evict ref_coal ref_skip_cb ref_qfull ref_fail
  local cb_perm cb_probe cb_short cb_bypass
  local cb_c2o cb_o2ho cb_ho2c cb_ho2o cb_state
  local db_acq db_rej db_intr db_bypass

  ref_ok="$(query_actuator_metric "campaignlink.cache.l1.refresh.requests" "result:success")"
  ref_evict="$(query_actuator_metric "campaignlink.cache.l1.refresh.requests" "result:evicted")"
  ref_coal="$(query_actuator_metric "campaignlink.cache.l1.refresh.requests" "result:coalesced")"
  ref_skip_cb="$(query_actuator_metric "campaignlink.cache.l1.refresh.requests" "result:skipped_circuit_open")"
  ref_qfull="$(query_actuator_metric "campaignlink.cache.l1.refresh.requests" "result:rejected_queue_full")"
  ref_fail="$(query_actuator_metric "campaignlink.cache.l1.refresh.requests" "result:failed")"

  cb_perm="$(query_actuator_metric "campaignlink.cache.redis.circuit_breaker.calls" "outcome:permitted")"
  cb_probe="$(query_actuator_metric "campaignlink.cache.redis.circuit_breaker.calls" "outcome:probe_permitted")"
  cb_short="$(query_actuator_metric "campaignlink.cache.redis.circuit_breaker.calls" "outcome:short_circuited")"
  cb_bypass="$(query_actuator_metric "campaignlink.cache.redis.circuit_breaker.calls" "outcome:bypass")"

  cb_c2o="$(query_actuator_metric "campaignlink.cache.redis.circuit_breaker.transitions" "from:closed" "to:open")"
  cb_o2ho="$(query_actuator_metric "campaignlink.cache.redis.circuit_breaker.transitions" "from:open" "to:half_open")"
  cb_ho2c="$(query_actuator_metric "campaignlink.cache.redis.circuit_breaker.transitions" "from:half_open" "to:closed")"
  cb_ho2o="$(query_actuator_metric "campaignlink.cache.redis.circuit_breaker.transitions" "from:half_open" "to:open")"
  cb_state="$(query_actuator_metric "campaignlink.cache.redis.circuit_breaker.state")"

  db_acq="$(query_actuator_metric "campaignlink.cache.db_backsource.requests" "result:acquired")"
  db_rej="$(query_actuator_metric "campaignlink.cache.db_backsource.requests" "result:rejected")"
  db_intr="$(query_actuator_metric "campaignlink.cache.db_backsource.requests" "result:interrupted")"
  db_bypass="$(query_actuator_metric "campaignlink.cache.db_backsource.requests" "result:bypass")"

  printf '%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s' \
    "${ref_ok}" "${ref_evict}" "${ref_coal}" "${ref_skip_cb}" "${ref_qfull}" "${ref_fail}" \
    "${cb_perm}" "${cb_probe}" "${cb_short}" "${cb_bypass}" \
    "${cb_c2o}" "${cb_o2ho}" "${cb_ho2c}" "${cb_ho2o}" "${cb_state}" \
    "${db_acq}" "${db_rej}" "${db_intr}" "${db_bypass}"
}

capture_stats_pipeline_metrics() {
  local ev_enq ev_qfull ev_shed ev_shut
  local fl_ok fl_fail q_size
  local deg_level deg_to_l1 deg_to_l2 deg_to_l0
  local l1_samp l1_unsamp
  local mq_prod_ok mq_prod_fail
  local mq_cons_app mq_cons_dup mq_cons_emp mq_cons_ret mq_cons_mal
  local bp_app bp_dup bp_emp bp_clicks

  ev_enq="$(query_actuator_metric "campaignlink.stats.async.events" "result:enqueued")"
  ev_qfull="$(query_actuator_metric "campaignlink.stats.async.events" "result:dropped_queue_full")"
  ev_shed="$(query_actuator_metric "campaignlink.stats.async.events" "result:dropped_degraded")"
  ev_shut="$(query_actuator_metric "campaignlink.stats.async.events" "result:dropped_shutdown")"

  fl_ok="$(query_actuator_metric "campaignlink.stats.async.flushes" "result:success")"
  fl_fail="$(query_actuator_metric "campaignlink.stats.async.flushes" "result:failed")"
  q_size="$(query_actuator_metric "campaignlink.stats.async.queue.size")"

  deg_level="$(query_actuator_metric "campaignlink.stats.degradation.level")"
  deg_to_l1="$(query_actuator_metric "campaignlink.stats.degradation.transitions" "to:level_1")"
  deg_to_l2="$(query_actuator_metric "campaignlink.stats.degradation.transitions" "to:level_2")"
  deg_to_l0="$(query_actuator_metric "campaignlink.stats.degradation.transitions" "to:level_0")"

  l1_samp="$(query_actuator_metric "campaignlink.stats.degradation.level1.events" "channel_mode:sampled")"
  l1_unsamp="$(query_actuator_metric "campaignlink.stats.degradation.level1.events" "channel_mode:unsampled")"

  mq_prod_ok="$(query_actuator_metric "campaignlink.stats.mq.produce" "result:success")"
  mq_prod_fail="$(query_actuator_metric "campaignlink.stats.mq.produce" "result:failed")"

  mq_cons_app="$(query_actuator_metric "campaignlink.stats.mq.consume" "result:applied")"
  mq_cons_dup="$(query_actuator_metric "campaignlink.stats.mq.consume" "result:duplicate")"
  mq_cons_emp="$(query_actuator_metric "campaignlink.stats.mq.consume" "result:empty")"
  mq_cons_ret="$(query_actuator_metric "campaignlink.stats.mq.consume" "result:retry")"
  mq_cons_mal="$(query_actuator_metric "campaignlink.stats.mq.consume" "result:malformed")"

  bp_app="$(query_actuator_metric "campaignlink.stats.batch.persist" "result:applied")"
  bp_dup="$(query_actuator_metric "campaignlink.stats.batch.persist" "result:duplicate")"
  bp_emp="$(query_actuator_metric "campaignlink.stats.batch.persist" "result:empty")"
  bp_clicks="$(query_actuator_metric "campaignlink.stats.batch.clicks.persisted")"

  printf '%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s' \
    "${ev_enq}" "${ev_qfull}" "${ev_shed}" "${ev_shut}" \
    "${fl_ok}" "${fl_fail}" "${q_size}" \
    "${deg_level}" "${deg_to_l1}" "${deg_to_l2}" "${deg_to_l0}" \
    "${l1_samp}" "${l1_unsamp}" \
    "${mq_prod_ok}" "${mq_prod_fail}" \
    "${mq_cons_app}" "${mq_cons_dup}" "${mq_cons_emp}" "${mq_cons_ret}" "${mq_cons_mal}" \
    "${bp_app}" "${bp_dup}" "${bp_emp}" "${bp_clicks}"
}

capture_hotkey_metrics() {
  local s_enq s_qfull s_skip s_shut
  local decays
  local t_c2h t_h2cool t_cool2h t_cool2c
  local active_cnt cooling_cnt top1_cnt l1_promos

  s_enq="$(query_actuator_metric "campaignlink.hotkey.samples" "result:enqueued")"
  s_qfull="$(query_actuator_metric "campaignlink.hotkey.samples" "result:dropped_queue_full")"
  s_skip="$(query_actuator_metric "campaignlink.hotkey.samples" "result:skipped_sampling")"
  s_shut="$(query_actuator_metric "campaignlink.hotkey.samples" "result:dropped_shutdown")"
  decays="$(query_actuator_metric "campaignlink.hotkey.decays")"

  t_c2h="$(query_actuator_metric "campaignlink.hotkey.transitions" "from:cold" "to:hot_l1")"
  t_h2cool="$(query_actuator_metric "campaignlink.hotkey.transitions" "from:hot_l1" "to:cooling")"
  t_cool2h="$(query_actuator_metric "campaignlink.hotkey.transitions" "from:cooling" "to:hot_l1")"
  t_cool2c="$(query_actuator_metric "campaignlink.hotkey.transitions" "from:cooling" "to:cold")"

  active_cnt="$(query_actuator_metric "campaignlink.hotkey.active.count")"
  cooling_cnt="$(query_actuator_metric "campaignlink.hotkey.cooling.count")"
  top1_cnt="$(query_actuator_metric "campaignlink.hotkey.top1.count")"
  l1_promos="$(query_actuator_metric "campaignlink.hotkey.l1.promotions")"

  printf '%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s' \
    "${s_enq}" "${s_qfull}" "${s_skip}" "${s_shut}" \
    "${decays}" \
    "${t_c2h}" "${t_h2cool}" "${t_cool2h}" "${t_cool2c}" \
    "${active_cnt}" "${cooling_cnt}" "${top1_cnt}" "${l1_promos}"
}

capture_risk_metrics() {
  local op_block op_unblock redir_blocked stale_rej active_bans

  op_block="$(query_actuator_metric "campaignlink.risk.ban.operations" "action:block")"
  op_unblock="$(query_actuator_metric "campaignlink.risk.ban.operations" "action:unblock")"
  redir_blocked="$(query_actuator_metric "campaignlink.risk.redirect.blocked")"
  stale_rej="$(query_actuator_metric "campaignlink.risk.ban.stale_version_rejected")"
  active_bans="$(query_actuator_metric "campaignlink.risk.ban.active.count")"

  printf '%s|%s|%s|%s|%s' \
    "${op_block}" "${op_unblock}" "${redir_blocked}" "${stale_rej}" "${active_bans}"
}

count_codes_still_hot() {
  local target_codes=("$@")
  if [ "${#target_codes[@]}" -eq 0 ] || ! command -v curl >/dev/null 2>&1; then
    printf '0'
    return 0
  fi
  local base="${BASE_URL%/}"
  local payload
  payload="$(curl -fsS --connect-timeout 2 --max-time 3 "${base}/api/hotkeys?limit=100" 2>/dev/null || true)"
  if [ -z "${payload}" ]; then
    printf ''
    return 0
  fi
  if [ -n "${PYTHON_BIN}" ]; then
    "${PYTHON_BIN}" -c '
import json, sys
targets = set(sys.argv[1:])
try:
    data = json.loads(sys.stdin.read())
    items = data.get("hotkeys") or []
    cnt = 0
    for item in items:
        if isinstance(item, dict) and item.get("shortCode") in targets and item.get("state") in ("HOT_L1", "COOLING"):
            cnt += 1
    print(cnt)
except Exception:
    print("")
' "${target_codes[@]}" <<< "${payload}" 2>/dev/null | tr -d '\r[:space:]' || true
    return 0
  fi
  if command -v jq >/dev/null 2>&1; then
    local joined
    joined="$(printf '%s\n' "${target_codes[@]}" | jq -R . | jq -s .)"
    printf '%s' "${payload}" | jq -r --argjson targets "${joined}" \
      '[(.hotkeys // [])[] | select((.shortCode as $c | $targets | index($c)) != null and (.state == "HOT_L1" or .state == "COOLING"))] | length' \
      2>/dev/null | tr -d '\r[:space:]' || true
    return 0
  fi
  printf ''
}

run_ban_purge_drill() {
  local campaign_id="$1"
  local delay_sec="$2"
  local log_file="$3"
  shift 3
  local hot_codes=("$@")
  local sleep_pid=""

  set +e
  trap 'if [ -n "${sleep_pid}" ]; then kill "${sleep_pid}" 2>/dev/null || true; fi; exit 1' TERM INT

  : > "${log_file}"

  if [ "${delay_sec}" -gt 0 ]; then
    sleep "${delay_sec}" &
    sleep_pid=$!
    wait "${sleep_pid}" 2>/dev/null || exit 1
    sleep_pid=""
  fi

  local pre_ban_hot
  pre_ban_hot="$(count_codes_still_hot "${hot_codes[@]}")"

  local base="${BASE_URL%/}"
  local ban_start_utc ban_completed_utc ban_completed_epoch
  ban_start_utc="$(date -u '+%Y-%m-%d %H:%M:%S UTC')"

  local ban_http_status="0"
  local ban_version="0"
  local ban_status="UNKNOWN"
  local ban_latency_ms="0"
  local probe_total="0"
  local probe_410="0"
  local probe_302_leaks="0"
  local probe_other="0"

  if [ -n "${PYTHON_BIN}" ]; then
    local py_result
    py_result="$("${PYTHON_BIN}" -c '
import http.client, json, sys, time, urllib.parse

base = sys.argv[1].rstrip("/")
cid = sys.argv[2]
codes = sys.argv[3:]
parsed = urllib.parse.urlsplit(base)
host = parsed.hostname
port = parsed.port or (443 if parsed.scheme == "https" else 80)
base_path = parsed.path.rstrip("/")

def new_conn():
    if parsed.scheme == "https":
        return http.client.HTTPSConnection(host, port, timeout=10.0)
    return http.client.HTTPConnection(host, port, timeout=10.0)

conn = new_conn()
t0 = time.monotonic()
body_bytes = json.dumps({"reason": "bench-experiment-5-ban-purge"}).encode("utf-8")
ban_status_code = 0
ban_ver = 0
ban_st = "UNKNOWN"
try:
    conn.request("POST", f"{base_path}/api/campaigns/{cid}/block", body=body_bytes,
                 headers={"Content-Type": "application/json", "Accept": "application/json"})
    resp = conn.getresponse()
    raw = resp.read().decode("utf-8", errors="replace")
    ban_status_code = resp.status
    if raw.strip():
        try:
            data = json.loads(raw)
            if isinstance(data, dict):
                ban_ver = int(data.get("banVersion") or 0)
                ban_st = str(data.get("status") or "UNKNOWN")
        except Exception:
            pass
except Exception:
    ban_status_code = 0
ban_ms = int(round((time.monotonic() - t0) * 1000))
ban_epoch = int(time.time())
ban_utc = time.strftime("%Y-%m-%d %H:%M:%S UTC", time.gmtime(ban_epoch))

probe_total = 100
probe_410 = 0
probe_302 = 0
probe_other = 0
for i in range(probe_total):
    code = codes[i % len(codes)]
    try:
        conn.request("GET", f"{base_path}/r/{code}",
                     headers={"User-Agent": "CampaignLink-Bench-BanPurge-Probe/1.0"})
        presp = conn.getresponse()
        praw = presp.read().decode("utf-8", errors="replace")
        pstatus = presp.status
        cc = (presp.getheader("Cache-Control") or "").lower()
        loc = presp.getheader("Location")
        if pstatus == 302:
            probe_302 += 1
        elif pstatus == 410:
            pcode = ""
            if praw.strip():
                try:
                    pdata = json.loads(praw)
                    if isinstance(pdata, dict):
                        pcode = str(pdata.get("code") or "")
                except Exception:
                    pass
            if pcode == "CAMPAIGN_BLOCKED" and "no-store" in cc and not loc:
                probe_410 += 1
            else:
                probe_other += 1
        else:
            probe_other += 1
    except Exception:
        probe_other += 1
        try:
            conn.close()
        except Exception:
            pass
        conn = new_conn()

try:
    conn.close()
except Exception:
    pass

print(f"{ban_status_code}|{ban_ver}|{ban_st}|{ban_ms}|{ban_epoch}|{ban_utc}|{probe_total}|{probe_410}|{probe_302}|{probe_other}")
' "${base}" "${campaign_id}" "${hot_codes[@]}" 2>/dev/null || true)"
    IFS='|' read -r ban_http_status ban_version ban_status ban_latency_ms ban_completed_epoch ban_completed_utc probe_total probe_410 probe_302_leaks probe_other <<< "${py_result:-0|0|UNKNOWN|0|0|N/A|0|0|0|0}"
  else
    local tmp_body="${log_file}.body"
    ban_http_status="$(curl -sS -o "${tmp_body}" -w '%{http_code}' --connect-timeout 3 --max-time 10 \
      -X POST -H "Content-Type: application/json" \
      -d '{"reason":"bench-experiment-5-ban-purge"}' \
      "${base}/api/campaigns/${campaign_id}/block" 2>/dev/null || printf '0')"
    IFS='|' read -r ban_completed_epoch ban_completed_utc <<< "$(date -u '+%s|%Y-%m-%d %H:%M:%S UTC')"
    if [ -f "${tmp_body}" ] && command -v jq >/dev/null 2>&1; then
      ban_version="$(jq -r '.banVersion // 0' "${tmp_body}" 2>/dev/null || printf '0')"
      ban_status="$(jq -r '.status // "UNKNOWN"' "${tmp_body}" 2>/dev/null || printf 'UNKNOWN')"
    fi
    rm -f "${tmp_body}"
    probe_total=100
    local i idx code resp_raw status_line loc_hdr cc_hdr body_txt body_code
    for i in $(seq 0 99); do
      idx=$(( i % ${#hot_codes[@]} ))
      code="${hot_codes[${idx}]}"
      resp_raw="$(curl -sS -i --connect-timeout 2 --max-time 5 "${base}/r/${code}" 2>/dev/null | tr -d '\r' || true)"
      status_line="$(printf '%s\n' "${resp_raw}" | head -n 1)"
      if printf '%s' "${status_line}" | grep -Eq '^HTTP/[0-9.]+ 302([[:space:]]|$)'; then
        probe_302_leaks=$(( probe_302_leaks + 1 ))
      elif printf '%s' "${status_line}" | grep -Eq '^HTTP/[0-9.]+ 410([[:space:]]|$)'; then
        loc_hdr="$(printf '%s\n' "${resp_raw}" | awk 'tolower($0) ~ /^location:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')"
        cc_hdr="$(printf '%s\n' "${resp_raw}" | awk 'tolower($0) ~ /^cache-control:/ {sub(/^[^:]*:[[:space:]]*/, ""); print; exit}')"
        body_txt="$(printf '%s\n' "${resp_raw}" | awk 'found {print} /^$/ {found=1}')"
        body_code="$(printf '%s' "${body_txt}" | jq -r '.code // empty' 2>/dev/null || true)"
        if [ "${body_code}" = "CAMPAIGN_BLOCKED" ] && [ -z "${loc_hdr}" ] && printf '%s' "${cc_hdr}" | grep -iq "no-store"; then
          probe_410=$(( probe_410 + 1 ))
        else
          probe_other=$(( probe_other + 1 ))
        fi
      else
        probe_other=$(( probe_other + 1 ))
      fi
    done
  fi

  local post_ban_hot
  post_ban_hot="$(count_codes_still_hot "${hot_codes[@]}")"

  {
    printf 'PRE_BAN_HOT_COUNT=%s\n' "${pre_ban_hot:-0}"
    printf 'BAN_START_UTC=%s\n' "${ban_start_utc}"
    printf 'BAN_COMPLETED_UTC=%s\n' "${ban_completed_utc}"
    printf 'BAN_COMPLETED_EPOCH=%s\n' "${ban_completed_epoch:-0}"
    printf 'BAN_LATENCY_MS=%s\n' "${ban_latency_ms:-0}"
    printf 'BAN_HTTP_STATUS=%s\n' "${ban_http_status:-0}"
    printf 'BAN_VERSION=%s\n' "${ban_version:-0}"
    printf 'BAN_STATUS=%s\n' "${ban_status:-UNKNOWN}"
    printf 'PROBE_TOTAL=%s\n' "${probe_total:-0}"
    printf 'PROBE_410=%s\n' "${probe_410:-0}"
    printf 'PROBE_302_LEAKS=%s\n' "${probe_302_leaks:-0}"
    printf 'PROBE_OTHER=%s\n' "${probe_other:-0}"
    printf 'POST_BAN_HOT_COUNT=%s\n' "${post_ban_hot:-}"
  } > "${log_file}"

  echo "[ban-purge] Emergency block executed at ${ban_completed_utc}: HTTP=${ban_http_status}, status=${ban_status}, banVersion=${ban_version}, latency=${ban_latency_ms}ms; post-ban probe: 410=${probe_410}/${probe_total}, 302_leaks=${probe_302_leaks}, other=${probe_other}; hotkeys=${pre_ban_hot:-?}->${post_ban_hot:-?}."
  exit 0
}

query_top_hotkeys_summary() {
  local limit="${1:-3}"
  if ! command -v curl >/dev/null 2>&1; then
    printf 'N/A'
    return 0
  fi
  local base="${BASE_URL%/}"
  local payload
  payload="$(curl -fsS --connect-timeout 2 --max-time 3 "${base}/api/hotkeys?limit=${limit}" 2>/dev/null || true)"
  if [ -z "${payload}" ]; then
    printf 'N/A'
    return 0
  fi
  if command -v jq >/dev/null 2>&1; then
    local parsed
    parsed="$(printf '%s' "${payload}" | jq -r \
      'if (.hotkeys | type) != "array" then "N/A" elif (.hotkeys | length) == 0 then "none" else (.hotkeys | map("\(.shortCode)(\(.estimatedCount),\(.state))") | join(", ")) end' \
      2>/dev/null | tr -d '\r' || true)"
    printf '%s' "${parsed:-N/A}"
    return 0
  fi
  if [ -n "${PYTHON_BIN}" ]; then
    local parsed
    parsed="$("${PYTHON_BIN}" -c '
import json, sys
try:
    data = json.loads(sys.stdin.read())
    items = data.get("hotkeys")
    if not isinstance(items, list):
        print("N/A")
    elif not items:
        print("none")
    else:
        print(", ".join(f"{it.get(\"shortCode\",\"?\")}({it.get(\"estimatedCount\",0)},{it.get(\"state\",\"?\")})" for it in items))
except Exception:
    print("N/A")
' <<< "${payload}" 2>/dev/null | tr -d '\r' || true)"
    printf '%s' "${parsed:-N/A}"
    return 0
  fi
  printf 'N/A'
}

wait_for_stats_pipeline_settle() {
  local max_wait_sec="${1:-10}"
  local min_wait_sec="${2:-2}"
  local campaign_id="${3:-}"
  local before_cons_app="${4:-}"
  local before_clicks="${5:-}"
  local attempts=$(( max_wait_sec * 2 ))
  local min_attempts=$(( min_wait_sec * 2 ))
  local prev_clicks=""
  local stable_hits=0
  local i

  for i in $(seq 1 "${attempts}"); do
    sleep 0.5
    if [ "${i}" -lt "${min_attempts}" ]; then
      continue
    fi
    local deg_raw q_raw cons_raw cur_clicks
    deg_raw="$(query_actuator_metric "campaignlink.stats.degradation.level")"
    q_raw="$(query_actuator_metric "campaignlink.stats.async.queue.size")"
    cons_raw="$(query_actuator_metric "campaignlink.stats.mq.consume" "result:applied")"
    cur_clicks=""
    if [ -n "${campaign_id}" ]; then
      cur_clicks="$(query_campaign_total_clicks "${campaign_id}")"
    fi

    local deg_ok="true"
    if is_number "${deg_raw}"; then
      local deg_int
      deg_int="$(awk -v v="${deg_raw}" 'BEGIN { printf "%.0f", v }')"
      [ "${deg_int}" -eq 0 ] || deg_ok="false"
    fi

    local q_ok="true"
    if is_number "${q_raw}"; then
      local q_int
      q_int="$(awk -v v="${q_raw}" 'BEGIN { printf "%.0f", v }')"
      [ "${q_int}" -eq 0 ] || q_ok="false"
    fi

    local cons_ok="true"
    if [ -n "${before_cons_app}" ] && is_number "${before_cons_app}" && is_number "${cons_raw}"; then
      local d_cons
      d_cons="$(calc_delta "${before_cons_app}" "${cons_raw}")"
      [ "${d_cons}" != "N/A" ] && [ "${d_cons}" -gt 0 ] || cons_ok="false"
    fi

    local clicks_ok="true"
    if [ -n "${before_clicks}" ] && is_number "${before_clicks}" && is_number "${cur_clicks}"; then
      local d_clicks
      d_clicks="$(calc_delta "${before_clicks}" "${cur_clicks}")"
      [ "${d_clicks}" != "N/A" ] && [ "${d_clicks}" -gt 0 ] || clicks_ok="false"
    fi

    if [ "${deg_ok}" = "true" ] && [ "${q_ok}" = "true" ] && [ "${cons_ok}" = "true" ] && [ "${clicks_ok}" = "true" ]; then
      if [ "${cur_clicks}" = "${prev_clicks}" ]; then
        stable_hits=$(( stable_hits + 1 ))
      else
        stable_hits=0
      fi
      if [ "${stable_hits}" -ge 1 ]; then
        return 0
      fi
    else
      stable_hits=0
    fi
    prev_clicks="${cur_clicks}"
  done
  return 0
}

run_breakdown_invalidator() {
  local mode="$1"
  local interval="$2"
  local wave_file="$3"
  shift 3
  local targets=("$@")
  local target_count="${#targets[@]}"
  local full_waves=0
  local partial_waves=0
  local failed_waves=0
  local sleep_pid=""

  set +e
  trap 'if [ -n "${sleep_pid}" ]; then kill "${sleep_pid}" 2>/dev/null || true; fi; exit 0' TERM INT

  printf 'FULL_WAVES=0\nPARTIAL_WAVES=0\nFAILED_WAVES=0\nTARGET_COUNT=%s\nMODE=%s\n' \
    "${target_count}" "${mode}" > "${wave_file}"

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
      if [ "${target_count}" -gt 0 ] && [ "${wave_ok}" -eq "${target_count}" ]; then
        full_waves=$(( full_waves + 1 ))
      elif [ "${wave_ok}" -gt 0 ]; then
        partial_waves=$(( partial_waves + 1 ))
      else
        failed_waves=$(( failed_waves + 1 ))
      fi
      printf 'FULL_WAVES=%s\nPARTIAL_WAVES=%s\nFAILED_WAVES=%s\nTARGET_COUNT=%s\nMODE=%s\n' \
        "${full_waves}" "${partial_waves}" "${failed_waves}" "${target_count}" "${mode}" > "${wave_file}"
    else
      if [ -f "${COMPOSE_FILE}" ] && command -v docker >/dev/null 2>&1 && [ "${target_count}" -gt 0 ]; then
        local redis_keys=()
        local code
        for code in "${targets[@]}"; do
          redis_keys+=("cl:route:${code}")
        done
        if docker compose -f "${COMPOSE_FILE}" exec -T redis redis-cli DEL "${redis_keys[@]}" >/dev/null 2>&1; then
          full_waves=$(( full_waves + 1 ))
        else
          failed_waves=$(( failed_waves + 1 ))
        fi
        printf 'FULL_WAVES=%s\nPARTIAL_WAVES=%s\nFAILED_WAVES=%s\nTARGET_COUNT=%s\nMODE=%s\n' \
          "${full_waves}" "${partial_waves}" "${failed_waves}" "${target_count}" "${mode}" > "${wave_file}"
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
  for svc in app mysql redis rocketmq-namesrv rocketmq-broker; do
    cid="$(docker compose -f "${COMPOSE_FILE}" --profile rocketmq ps -q "${svc}" 2>/dev/null | head -n 1 | tr -d '\r[:space:]' || true)"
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

calc_l1_hit_rate() {
  local fresh="$1"
  local stale="$2"
  local miss="$3"
  if ! is_uint "${fresh}" || ! is_uint "${miss}"; then
    printf 'N/A'
    return 0
  fi
  local hits="${fresh}"
  if is_uint "${stale}"; then
    hits=$(( hits + stale ))
  fi
  local total=$(( hits + miss ))
  if [ "${total}" -eq 0 ]; then
    printf 'N/A'
    return 0
  fi
  awk -v h="${hits}" -v t="${total}" 'BEGIN { printf "%.2f%%", (h * 100.0) / t; }'
}

format_cb_state() {
  local raw="$1"
  if ! is_number "${raw}"; then
    printf 'N/A'
    return 0
  fi
  local code
  code="$(awk -v v="${raw}" 'BEGIN { printf "%.0f", v }')"
  case "${code}" in
    0) printf 'CLOSED (0)' ;;
    1) printf 'HALF_OPEN (1)' ;;
    2) printf 'OPEN (2)' ;;
    *) printf 'UNKNOWN (%s)' "${code}" ;;
  esac
}

format_degradation_level() {
  local raw="$1"
  if ! is_number "${raw}"; then
    printf 'N/A'
    return 0
  fi
  local code
  code="$(awk -v v="${raw}" 'BEGIN { printf "%.0f", v }')"
  case "${code}" in
    0) printf 'LEVEL_0 (0)' ;;
    1) printf 'LEVEL_1 (1)' ;;
    2) printf 'LEVEL_2 (2)' ;;
    *) printf 'UNKNOWN (%s)' "${code}" ;;
  esac
}

format_int_gauge() {
  local raw="$1"
  if ! is_number "${raw}"; then
    printf 'N/A'
    return 0
  fi
  awk -v v="${raw}" 'BEGIN { printf "%.0f", v }'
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

parse_kv_file() {
  local file_path="$1"
  local key="$2"
  if [ ! -f "${file_path}" ]; then
    printf ''
    return 0
  fi
  awk -F= -v k="${key}" '$1 == k { sub(/^[^=]*=/, ""); print; exit }' "${file_path}"
}

SUMMARY_FILE="${OUTPUT_DIR}/summary.md"
STATS_SECTION_FILE="${OUTPUT_DIR}/.stats_section.md"
TELEMETRY_SECTION_FILE="${OUTPUT_DIR}/.telemetry_section.md"
RESILIENCE_SECTION_FILE="${OUTPUT_DIR}/.resilience_section.md"
STATS_PIPELINE_SECTION_FILE="${OUTPUT_DIR}/.stats_pipeline_section.md"
HOTKEY_SECTION_FILE="${OUTPUT_DIR}/.hotkey_section.md"
FAULT_TIMELINE_SECTION_FILE="${OUTPUT_DIR}/.fault_timeline_section.md"
MQ_FAULT_TIMELINE_SECTION_FILE="${OUTPUT_DIR}/.mq_fault_timeline_section.md"
BAN_PURGE_SECTION_FILE="${OUTPUT_DIR}/.ban_purge_section.md"
RUN_TIMESTAMP_UTC="$(date -u '+%Y-%m-%d %H:%M:%S UTC')"
CAMPAIGN_ID="$(extract_campaign_id)"

: > "${STATS_SECTION_FILE}"
: > "${TELEMETRY_SECTION_FILE}"
: > "${RESILIENCE_SECTION_FILE}"
: > "${STATS_PIPELINE_SECTION_FILE}"
: > "${HOTKEY_SECTION_FILE}"
: > "${FAULT_TIMELINE_SECTION_FILE}"
: > "${MQ_FAULT_TIMELINE_SECTION_FILE}"
: > "${BAN_PURGE_SECTION_FILE}"

{
  printf '# Benchmark Summary\n\n'
  printf -- '- **Timestamp**: %s\n' "${RUN_TIMESTAMP_UTC}"
  printf -- '- **Image Tag**: `%s`\n' "${IMAGE_TAG}"
  printf -- '- **Cache Profile**: `%s`\n' "${CACHE_PROFILE}"
  printf -- '- **Target Base URL**: `%s`\n' "${BASE_URL}"
  if [ "${HAS_REDIS_OUTAGE}" = "true" ] && [ "${HOT_COUNT_EXPLICIT}" != "true" ]; then
    printf -- '- **Seeded Short Codes**: `%s` (`HOT_COUNT=%s`, `redis-outage` default `HOT_COUNT=%s` capped by total)\n' \
      "${CODE_COUNT}" "${HOT_COUNT}" "${OUTAGE_DEFAULT_HOT_COUNT}"
  else
    printf -- '- **Seeded Short Codes**: `%s` (`HOT_COUNT=%s`)\n' "${CODE_COUNT}" "${HOT_COUNT}"
  fi
  if [ "${HAS_REDIS_OUTAGE}" = "true" ] || [ "${HAS_MQ_OUTAGE}" = "true" ] || [ "${HAS_BAN_PURGE}" = "true" ]; then
    printf -- '- **wrk Profile**: threads=`%s`, connections=`%s`, warmup=`%ss`, duration=`%ss`, breakdown_interval=`%ss`, fault_delay=`%ss`, fault_duration=`%ss`\n' \
      "${THREADS}" "${CONNECTIONS}" "${WARMUP}" "${DURATION}" "${BREAKDOWN_INTERVAL}" "${FAULT_DELAY}" "${FAULT_DURATION}"
  else
    printf -- '- **wrk Profile**: threads=`%s`, connections=`%s`, warmup=`%ss`, duration=`%ss`, breakdown_interval=`%ss`\n' \
      "${THREADS}" "${CONNECTIONS}" "${WARMUP}" "${DURATION}" "${BREAKDOWN_INTERVAL}"
  fi
  if [[ ",${SCENARIOS//[[:space:]]/}," =~ ,(penetration|redis-outage), ]]; then
    printf -- '- **Mixed traffic**: `penetration` and `redis-outage` use `%s` wrk threads (one per connection) for exact response attribution.\n' "${CONNECTIONS}"
  fi
  printf -- '- **Scenarios**: `%s`\n\n' "${SCENARIOS}"

  printf '## Throughput, Latency & Storage Load\n\n'
  printf '| Scenario | QPS (req/s) | Avg Latency | P50 | P75 | P90 | P99 | HTTP 302 | HTTP 404 | HTTP 503 | Unexpected Errors | MySQL QPS | MySQL SELECT/s | MySQL INSERT/s | Redis OPS |\n'
  printf '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n'
} > "${SUMMARY_FILE}"

for raw_scenario in "${SCENARIO_LIST[@]}"; do
  SCENARIO="$(printf '%s' "${raw_scenario}" | tr -d '[:space:]')"
  LUA_SCRIPT="$(resolve_lua_script "${SCENARIO}")"
  WARMUP_LOG="${OUTPUT_DIR}/${SCENARIO}_warmup.log"
  WRK_LOG="${OUTPUT_DIR}/${SCENARIO}_wrk.log"
  STATS_FILE="${OUTPUT_DIR}/${SCENARIO}_docker_stats.txt"

  # wrk shares Lua callbacks across all connections on a thread. Keep one
  # outstanding request per Lua state when classifying valid vs missing codes.
  SCENARIO_THREADS="${THREADS}"
  if [ "${SCENARIO}" = "penetration" ] || [ "${SCENARIO}" = "redis-outage" ]; then
    SCENARIO_THREADS="${CONNECTIONS}"
  fi

  SCENARIO_HOT_COUNT="${HOT_COUNT}"
  if [ "${SCENARIO}" = "redis-outage" ] && [ "${HOT_COUNT_EXPLICIT}" != "true" ]; then
    SCENARIO_HOT_COUNT="${OUTAGE_DEFAULT_HOT_COUNT}"
  fi
  if [ "${SCENARIO_HOT_COUNT}" -gt "${CODE_COUNT}" ]; then
    SCENARIO_HOT_COUNT="${CODE_COUNT}"
  fi

  echo "=== Scenario: ${SCENARIO} (HOT_COUNT=${SCENARIO_HOT_COUNT}) ==="

  REDIS_CID_FOR_OUTAGE=""
  REDIS_CNAME_FOR_OUTAGE=""
  MQ_CID_FOR_OUTAGE=""
  MQ_CNAME_FOR_OUTAGE=""
  EFF_FAULT_DELAY="${FAULT_DELAY}"
  EFF_FAULT_DURATION="${FAULT_DURATION}"
  EFF_FAULT_RECOVERY="0"
  FAULT_CLAMPED="false"
  EFF_BAN_DELAY="${FAULT_DELAY}"
  BAN_PURGE_HOT_CODES=()

  if [ "${SCENARIO}" = "redis-outage" ]; then
    REDIS_CID_FOR_OUTAGE="$(get_redis_container_id)"
    if [ -z "${REDIS_CID_FOR_OUTAGE}" ]; then
      echo "Error: cannot locate running 'redis' container via docker compose (${COMPOSE_FILE}) for redis-outage scenario." >&2
      exit 1
    fi
    REDIS_CNAME_FOR_OUTAGE="$(docker inspect -f '{{.Name}}' "${REDIS_CID_FOR_OUTAGE}" 2>/dev/null | sed 's#^/##' | tr -d '\r[:space:]' || true)"
    REDIS_CNAME_FOR_OUTAGE="${REDIS_CNAME_FOR_OUTAGE:-${REDIS_CID_FOR_OUTAGE}}"

    IFS='|' read -r EFF_FAULT_DELAY EFF_FAULT_DURATION EFF_FAULT_RECOVERY FAULT_CLAMPED \
      <<< "$(compute_fault_schedule "${DURATION}" "${FAULT_DELAY}" "${FAULT_DURATION}")"

    if [ "${FAULT_CLAMPED}" = "true" ]; then
      echo "[redis-outage] Warning: --duration (${DURATION}s) is shorter than --fault-delay (${FAULT_DELAY}s) + --fault-duration (${FAULT_DURATION}s) + recovery; clamped to delay=${EFF_FAULT_DELAY}s, pause=${EFF_FAULT_DURATION}s, recovery=${EFF_FAULT_RECOVERY}s (recommended --duration >= 35s)." >&2
    elif [ "${DURATION}" -lt 35 ]; then
      echo "[redis-outage] Note: --duration=${DURATION}s (delay=${EFF_FAULT_DELAY}s, pause=${EFF_FAULT_DURATION}s, recovery=${EFF_FAULT_RECOVERY}s); >=35s is recommended to observe full circuit-breaker self-healing."
    fi
  elif [ "${SCENARIO}" = "mq-outage" ]; then
    MQ_CID_FOR_OUTAGE="$(get_rocketmq_broker_container_id)"
    if [ -z "${MQ_CID_FOR_OUTAGE}" ]; then
      echo "Error: cannot locate running 'rocketmq-broker' container via docker compose (${COMPOSE_FILE} --profile rocketmq) for mq-outage scenario." >&2
      exit 1
    fi
    MQ_CNAME_FOR_OUTAGE="$(docker inspect -f '{{.Name}}' "${MQ_CID_FOR_OUTAGE}" 2>/dev/null | sed 's#^/##' | tr -d '\r[:space:]' || true)"
    MQ_CNAME_FOR_OUTAGE="${MQ_CNAME_FOR_OUTAGE:-${MQ_CID_FOR_OUTAGE}}"

    IFS='|' read -r EFF_FAULT_DELAY EFF_FAULT_DURATION EFF_FAULT_RECOVERY FAULT_CLAMPED \
      <<< "$(compute_fault_schedule "${DURATION}" "${FAULT_DELAY}" "${FAULT_DURATION}")"

    if [ "${FAULT_CLAMPED}" = "true" ]; then
      echo "[mq-outage] Warning: --duration (${DURATION}s) is shorter than --fault-delay (${FAULT_DELAY}s) + --fault-duration (${FAULT_DURATION}s) + recovery; clamped to delay=${EFF_FAULT_DELAY}s, pause=${EFF_FAULT_DURATION}s, recovery=${EFF_FAULT_RECOVERY}s (recommended --duration >= 40s)." >&2
    elif [ "${DURATION}" -lt 35 ]; then
      echo "[mq-outage] Note: --duration=${DURATION}s (delay=${EFF_FAULT_DELAY}s, pause=${EFF_FAULT_DURATION}s, recovery=${EFF_FAULT_RECOVERY}s); >=40s is recommended to observe full LEVEL_2 trip and LEVEL_0 self-healing."
    fi
  elif [ "${SCENARIO}" = "ban-purge" ]; then
    if [ -z "${CAMPAIGN_ID}" ]; then
      echo "Error: [ban-purge] requires --meta-file containing campaign_id to execute POST /api/campaigns/{id}/block." >&2
      exit 1
    fi
    if [ "${EFF_BAN_DELAY}" -ge "${DURATION}" ]; then
      EFF_BAN_DELAY=$(( DURATION / 3 ))
      if [ "${EFF_BAN_DELAY}" -lt 1 ]; then
        EFF_BAN_DELAY=1
      fi
      echo "[ban-purge] Warning: --fault-delay (${FAULT_DELAY}s) >= --duration (${DURATION}s); clamped ban delay to ${EFF_BAN_DELAY}s." >&2
    fi
    while IFS= read -r scode; do
      [ -n "${scode}" ] && BAN_PURGE_HOT_CODES+=("${scode}")
    done <<< "$(extract_hot_short_codes "${SCENARIO_HOT_COUNT}")"
  fi

  BREAKDOWN_MODE=""
  BREAKDOWN_TARGETS=()
  if [ "${SCENARIO}" = "breakdown" ]; then
    if [ -n "${META_FILE}" ]; then
      if [ ! -f "${META_FILE}" ]; then
        echo "Error: [breakdown] --meta-file not found: ${META_FILE}" >&2
        exit 1
      fi
      if ! command -v curl >/dev/null 2>&1; then
        echo "Error: [breakdown] --meta-file was provided for PATCH invalidation, but curl is not installed." >&2
        exit 1
      fi
      RESOLVED_HOT_IDS="$(resolve_breakdown_hot_link_ids "${SCENARIO_HOT_COUNT}")"
      while IFS= read -r lid; do
        [ -n "${lid}" ] && BREAKDOWN_TARGETS+=("${lid}")
      done <<< "${RESOLVED_HOT_IDS}"
      BREAKDOWN_MODE="patch"
    else
      while IFS= read -r scode; do
        [ -n "${scode}" ] && BREAKDOWN_TARGETS+=("${scode}")
      done <<< "$(extract_hot_short_codes "${SCENARIO_HOT_COUNT}")"
      BREAKDOWN_MODE="redis"
    fi
  fi

  if [ "${WARMUP}" -gt 0 ]; then
    if [ "${SCENARIO}" = "redis-outage" ]; then
      echo "[${SCENARIO}] Targeted hot-set warmup (top ${SCENARIO_HOT_COUNT} hot codes only, Redis healthy)..."
      warm_hot_codes_only "${SCENARIO_HOT_COUNT}" "${WARMUP_LOG}"
    else
      echo "[${SCENARIO}] Warmup (${WARMUP}s, -t${SCENARIO_THREADS} -c${CONNECTIONS})..."
      SHORT_CODES_FILE="${CODES_FILE}" HOT_COUNT="${SCENARIO_HOT_COUNT}" \
        wrk -t"${SCENARIO_THREADS}" -c"${CONNECTIONS}" -d"${WARMUP}s" -s "${LUA_SCRIPT}" "${BASE_URL}" \
        > "${WARMUP_LOG}" 2>&1
    fi
    if [ "${SCENARIO}" = "mq-outage" ]; then
      echo "[${SCENARIO}] Settling warmup stats pipeline before baseline snapshot..."
      wait_for_stats_pipeline_settle 3 1 "${CAMPAIGN_ID}" "" ""
    fi
  else
    echo "[${SCENARIO}] Warmup skipped (--warmup 0)."
  fi

  IFS='|' read -r MYSQL_Q_BEFORE MYSQL_SELECT_BEFORE MYSQL_INSERT_BEFORE <<< "$(get_mysql_counters)"
  REDIS_BEFORE="$(get_redis_commands)"
  METRICS_BEFORE="$(capture_cache_metrics)"
  RESILIENCE_BEFORE="$(capture_resilience_metrics)"
  STATS_PIPELINE_BEFORE="$(capture_stats_pipeline_metrics)"
  HOTKEY_BEFORE="$(capture_hotkey_metrics)"
  RISK_BEFORE="$(capture_risk_metrics)"
  CAMPAIGN_CLICKS_BEFORE="$(query_campaign_total_clicks "${CAMPAIGN_ID}")"
  echo "[${SCENARIO}] Pre-run counters: MySQL Questions=${MYSQL_Q_BEFORE:-N/A}, Com_select=${MYSQL_SELECT_BEFORE:-N/A}, Com_insert=${MYSQL_INSERT_BEFORE:-N/A}, Redis commands=${REDIS_BEFORE:-N/A}, Campaign clicks=${CAMPAIGN_CLICKS_BEFORE:-N/A}"

  STATS_DELAY=$(( DURATION > 2 ? DURATION / 2 : 1 ))
  capture_docker_stats_snapshot "${STATS_FILE}" "${STATS_DELAY}" &
  STATS_PID=$!

  INVALIDATION_WAVES="-"
  if [ "${SCENARIO}" = "breakdown" ]; then
    BREAKDOWN_WAVE_FILE="${OUTPUT_DIR}/.${SCENARIO}_waves.tmp"
    if [ "${BREAKDOWN_MODE}" = "patch" ]; then
      echo "[${SCENARIO}] Starting background invalidator (mode=PATCH /api/tracking-links/{id}/status, interval=${BREAKDOWN_INTERVAL}s, targets=${#BREAKDOWN_TARGETS[@]} links: ${BREAKDOWN_TARGETS[*]})..."
    else
      echo "[${SCENARIO}] Starting background invalidator (mode=redis-cli DEL fallback, interval=${BREAKDOWN_INTERVAL}s, targets=${#BREAKDOWN_TARGETS[@]} keys: ${BREAKDOWN_TARGETS[*]})..."
    fi
    run_breakdown_invalidator "${BREAKDOWN_MODE}" "${BREAKDOWN_INTERVAL}" "${BREAKDOWN_WAVE_FILE}" "${BREAKDOWN_TARGETS[@]}" &
    INVALIDATOR_PID=$!
  fi

  MEASURE_START_UTC="$(date -u '+%Y-%m-%d %H:%M:%S UTC')"
  MEASURE_START_EPOCH="$(date -u '+%s')"
  if [ "${SCENARIO}" = "redis-outage" ]; then
    FAULT_LOG_FILE="${OUTPUT_DIR}/.${SCENARIO}_fault.tmp"
    REDIS_OUTAGE_TARGET_CONTAINER="${REDIS_CID_FOR_OUTAGE}"
    echo "[${SCENARIO}] Scheduling Redis fault injection on ${REDIS_CNAME_FOR_OUTAGE} (${REDIS_CID_FOR_OUTAGE}): delay=${EFF_FAULT_DELAY}s, pause=${EFF_FAULT_DURATION}s, recovery=${EFF_FAULT_RECOVERY}s..."
    run_container_fault_injector "${REDIS_CID_FOR_OUTAGE}" "${EFF_FAULT_DELAY}" "${EFF_FAULT_DURATION}" "${FAULT_LOG_FILE}" "redis-outage" &
    FAULT_INJECTOR_PID=$!
  elif [ "${SCENARIO}" = "mq-outage" ]; then
    FAULT_LOG_FILE="${OUTPUT_DIR}/.${SCENARIO}_fault.tmp"
    MQ_OUTAGE_TARGET_CONTAINER="${MQ_CID_FOR_OUTAGE}"
    echo "[${SCENARIO}] Scheduling RocketMQ Broker fault injection on ${MQ_CNAME_FOR_OUTAGE} (${MQ_CID_FOR_OUTAGE}): delay=${EFF_FAULT_DELAY}s, pause=${EFF_FAULT_DURATION}s, recovery=${EFF_FAULT_RECOVERY}s..."
    run_container_fault_injector "${MQ_CID_FOR_OUTAGE}" "${EFF_FAULT_DELAY}" "${EFF_FAULT_DURATION}" "${FAULT_LOG_FILE}" "mq-outage" &
    FAULT_INJECTOR_PID=$!
  elif [ "${SCENARIO}" = "ban-purge" ]; then
    BAN_PURGE_LOG_FILE="${OUTPUT_DIR}/.${SCENARIO}_drill.tmp"
    echo "[${SCENARIO}] Scheduling emergency campaign block + 100-req post-ban zero-leak probe on campaign ${CAMPAIGN_ID}: delay=${EFF_BAN_DELAY}s, hot_codes=${BAN_PURGE_HOT_CODES[*]}..."
    run_ban_purge_drill "${CAMPAIGN_ID}" "${EFF_BAN_DELAY}" "${BAN_PURGE_LOG_FILE}" "${BAN_PURGE_HOT_CODES[@]}" &
    BAN_PURGE_DRILL_PID=$!
  fi

  echo "[${SCENARIO}] Measuring (${DURATION}s, -t${SCENARIO_THREADS} -c${CONNECTIONS})..."
  WRK_EXIT=0
  SHORT_CODES_FILE="${CODES_FILE}" CODES_FILE="${CODES_FILE}" \
    HOT_COUNT="${SCENARIO_HOT_COUNT}" HOT_RATIO="${HOT_RATIO}" MISS_RATIO="${MISS_RATIO}" \
    wrk -t"${SCENARIO_THREADS}" -c"${CONNECTIONS}" -d"${DURATION}s" --latency -s "${LUA_SCRIPT}" "${BASE_URL}" \
    > "${WRK_LOG}" 2>&1 &
  WRK_PID=$!
  wait "${WRK_PID}" || WRK_EXIT=$?
  WRK_PID=""
  MEASURE_END_UTC="$(date -u '+%Y-%m-%d %H:%M:%S UTC')"
  MEASURE_END_EPOCH="$(date -u '+%s')"

  stop_breakdown_invalidator

  MQ_PAUSE_UTC=""
  MQ_PAUSE_EPOCH=""
  MQ_PAUSE_STATUS=""
  MQ_UNPAUSE_UTC=""
  MQ_UNPAUSE_EPOCH=""
  MQ_UNPAUSE_STATUS=""
  MQ_FAULT_INJECTOR_EXIT=0

  if [ "${SCENARIO}" = "redis-outage" ]; then
    FAULT_INJECTOR_EXIT=0
    if [ "${WRK_EXIT}" -eq 0 ] && [ -n "${FAULT_INJECTOR_PID}" ]; then
      if kill -0 "${FAULT_INJECTOR_PID}" 2>/dev/null; then
        stop_fault_injector
        FAULT_INJECTOR_EXIT=1
      else
        wait "${FAULT_INJECTOR_PID}" 2>/dev/null || FAULT_INJECTOR_EXIT=$?
        FAULT_INJECTOR_PID=""
      fi
    else
      stop_fault_injector
      FAULT_INJECTOR_EXIT=1
    fi
    ensure_container_unpaused "${REDIS_OUTAGE_TARGET_CONTAINER}"
    REDIS_OUTAGE_TARGET_CONTAINER=""

    PAUSE_UTC="$(parse_kv_file "${FAULT_LOG_FILE}" "PAUSE_UTC")"
    PAUSE_EPOCH="$(parse_kv_file "${FAULT_LOG_FILE}" "PAUSE_EPOCH")"
    PAUSE_STATUS="$(parse_kv_file "${FAULT_LOG_FILE}" "PAUSE_STATUS")"
    UNPAUSE_UTC="$(parse_kv_file "${FAULT_LOG_FILE}" "UNPAUSE_UTC")"
    UNPAUSE_EPOCH="$(parse_kv_file "${FAULT_LOG_FILE}" "UNPAUSE_EPOCH")"
    UNPAUSE_STATUS="$(parse_kv_file "${FAULT_LOG_FILE}" "UNPAUSE_STATUS")"
    rm -f "${FAULT_LOG_FILE}"
    FAULT_LOG_FILE=""

    DRILL_FAIL_REASONS=()
    if [ "${PAUSE_STATUS}" != "ok (paused=true)" ]; then
      DRILL_FAIL_REASONS+=("pause=${PAUSE_STATUS:-not_executed}")
    fi
    if [ "${UNPAUSE_STATUS}" != "ok (paused=false)" ]; then
      DRILL_FAIL_REASONS+=("unpause=${UNPAUSE_STATUS:-not_executed}")
    fi
    if ! is_uint "${PAUSE_EPOCH}" || [ "${PAUSE_EPOCH}" -lt "${MEASURE_START_EPOCH}" ] || [ "${PAUSE_EPOCH}" -gt "${MEASURE_END_EPOCH}" ]; then
      DRILL_FAIL_REASONS+=("pause_outside_measurement_window")
    fi
    if ! is_uint "${UNPAUSE_EPOCH}" || [ "${UNPAUSE_EPOCH}" -lt "${MEASURE_START_EPOCH}" ] || [ "${UNPAUSE_EPOCH}" -gt "${MEASURE_END_EPOCH}" ]; then
      DRILL_FAIL_REASONS+=("unpause_outside_measurement_window")
    fi
    if is_uint "${PAUSE_EPOCH}" && is_uint "${UNPAUSE_EPOCH}" && [ "${UNPAUSE_EPOCH}" -lt "${PAUSE_EPOCH}" ]; then
      DRILL_FAIL_REASONS+=("unpause_preceded_pause")
    fi
    if [ "${FAULT_INJECTOR_EXIT}" -ne 0 ] && [ "${#DRILL_FAIL_REASONS[@]}" -eq 0 ]; then
      DRILL_FAIL_REASONS+=("injector_exit=${FAULT_INJECTOR_EXIT}")
    fi

    if [ "${#DRILL_FAIL_REASONS[@]}" -eq 0 ]; then
      DRILL_VALIDATION="PASSED"
    else
      DRILL_REASON_TEXT="$(IFS='; '; printf '%s' "${DRILL_FAIL_REASONS[*]}")"
      DRILL_VALIDATION="FAILED (${DRILL_REASON_TEXT})"
      FAILED_DRILLS+=("redis-outage fault drill validation failed: ${DRILL_REASON_TEXT}")
      BENCH_EXIT_CODE=1
      echo "[${SCENARIO}] Error: fault drill validation failed (${DRILL_REASON_TEXT}). Diagnostic summary and artifacts will still be written before exiting non-zero." >&2
    fi

    {
      printf '| `%s` (`%s`) | %ss (req: %ss) | %ss (req: %ss) | %ss | %s | %s (%s) | %s (%s) | %s | %s |\n' \
        "${REDIS_CNAME_FOR_OUTAGE}" \
        "${REDIS_CID_FOR_OUTAGE:0:12}" \
        "${EFF_FAULT_DELAY}" "${FAULT_DELAY}" \
        "${EFF_FAULT_DURATION}" "${FAULT_DURATION}" \
        "${EFF_FAULT_RECOVERY}" \
        "${MEASURE_START_UTC}" \
        "${PAUSE_UTC:-N/A}" "${PAUSE_STATUS:-not_executed}" \
        "${UNPAUSE_UTC:-N/A}" "${UNPAUSE_STATUS:-not_executed}" \
        "${MEASURE_END_UTC}" \
        "${DRILL_VALIDATION}"
    } >> "${FAULT_TIMELINE_SECTION_FILE}"
  elif [ "${SCENARIO}" = "mq-outage" ]; then
    if [ "${WRK_EXIT}" -eq 0 ] && [ -n "${FAULT_INJECTOR_PID}" ]; then
      if kill -0 "${FAULT_INJECTOR_PID}" 2>/dev/null; then
        stop_fault_injector
        MQ_FAULT_INJECTOR_EXIT=1
      else
        wait "${FAULT_INJECTOR_PID}" 2>/dev/null || MQ_FAULT_INJECTOR_EXIT=$?
        FAULT_INJECTOR_PID=""
      fi
    else
      stop_fault_injector
      MQ_FAULT_INJECTOR_EXIT=1
    fi
    ensure_container_unpaused "${MQ_OUTAGE_TARGET_CONTAINER}"
    MQ_OUTAGE_TARGET_CONTAINER=""

    MQ_PAUSE_UTC="$(parse_kv_file "${FAULT_LOG_FILE}" "PAUSE_UTC")"
    MQ_PAUSE_EPOCH="$(parse_kv_file "${FAULT_LOG_FILE}" "PAUSE_EPOCH")"
    MQ_PAUSE_STATUS="$(parse_kv_file "${FAULT_LOG_FILE}" "PAUSE_STATUS")"
    MQ_UNPAUSE_UTC="$(parse_kv_file "${FAULT_LOG_FILE}" "UNPAUSE_UTC")"
    MQ_UNPAUSE_EPOCH="$(parse_kv_file "${FAULT_LOG_FILE}" "UNPAUSE_EPOCH")"
    MQ_UNPAUSE_STATUS="$(parse_kv_file "${FAULT_LOG_FILE}" "UNPAUSE_STATUS")"
    rm -f "${FAULT_LOG_FILE}"
    FAULT_LOG_FILE=""
  elif [ "${SCENARIO}" = "ban-purge" ]; then
    BAN_PURGE_DRILL_EXIT=0
    if [ -n "${BAN_PURGE_DRILL_PID}" ]; then
      wait "${BAN_PURGE_DRILL_PID}" 2>/dev/null || BAN_PURGE_DRILL_EXIT=$?
      BAN_PURGE_DRILL_PID=""
    fi
    BP_PRE_BAN_HOT="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "PRE_BAN_HOT_COUNT")"
    BP_BAN_START_UTC="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "BAN_START_UTC")"
    BP_BAN_COMPLETED_UTC="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "BAN_COMPLETED_UTC")"
    BP_BAN_COMPLETED_EPOCH="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "BAN_COMPLETED_EPOCH")"
    BP_BAN_LATENCY_MS="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "BAN_LATENCY_MS")"
    BP_BAN_HTTP_STATUS="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "BAN_HTTP_STATUS")"
    BP_BAN_VERSION="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "BAN_VERSION")"
    BP_BAN_STATUS="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "BAN_STATUS")"
    BP_PROBE_TOTAL="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "PROBE_TOTAL")"
    BP_PROBE_410="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "PROBE_410")"
    BP_PROBE_302_LEAKS="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "PROBE_302_LEAKS")"
    BP_PROBE_OTHER="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "PROBE_OTHER")"
    BP_POST_BAN_HOT="$(parse_kv_file "${BAN_PURGE_LOG_FILE}" "POST_BAN_HOT_COUNT")"
    rm -f "${BAN_PURGE_LOG_FILE}"
    BAN_PURGE_LOG_FILE=""
  fi

  wait "${STATS_PID}" 2>/dev/null || true
  STATS_PID=""

  if [ "${SCENARIO}" = "breakdown" ]; then
    FULL_WAVES="0"
    PARTIAL_WAVES="0"
    FAILED_WAVES="0"
    WAVE_TARGETS="${#BREAKDOWN_TARGETS[@]}"
    WAVE_MODE="${BREAKDOWN_MODE}"
    if [ -n "${BREAKDOWN_WAVE_FILE}" ] && [ -f "${BREAKDOWN_WAVE_FILE}" ]; then
      FULL_WAVES="$(parse_kv_file "${BREAKDOWN_WAVE_FILE}" "FULL_WAVES")"
      PARTIAL_WAVES="$(parse_kv_file "${BREAKDOWN_WAVE_FILE}" "PARTIAL_WAVES")"
      FAILED_WAVES="$(parse_kv_file "${BREAKDOWN_WAVE_FILE}" "FAILED_WAVES")"
      WAVE_TARGETS="$(parse_kv_file "${BREAKDOWN_WAVE_FILE}" "TARGET_COUNT")"
      WAVE_MODE="$(parse_kv_file "${BREAKDOWN_WAVE_FILE}" "MODE")"
      rm -f "${BREAKDOWN_WAVE_FILE}"
      BREAKDOWN_WAVE_FILE=""
    fi
    FULL_WAVES="${FULL_WAVES:-0}"
    PARTIAL_WAVES="${PARTIAL_WAVES:-0}"
    FAILED_WAVES="${FAILED_WAVES:-0}"
    WAVE_TARGETS="${WAVE_TARGETS:-${#BREAKDOWN_TARGETS[@]}}"
    WAVE_MODE="${WAVE_MODE:-${BREAKDOWN_MODE}}"
    if [ "${FAILED_WAVES}" -gt 0 ]; then
      INVALIDATION_WAVES="${FULL_WAVES} full / ${PARTIAL_WAVES} partial / ${FAILED_WAVES} failed"
    else
      INVALIDATION_WAVES="${FULL_WAVES} full / ${PARTIAL_WAVES} partial"
    fi
    echo "[${SCENARIO}] Completed invalidation waves: full=${FULL_WAVES}, partial=${PARTIAL_WAVES}, failed=${FAILED_WAVES} (mode=${WAVE_MODE}, targets=${WAVE_TARGETS})"
  fi

  if [ "${WRK_EXIT}" -ne 0 ]; then
    echo "[${SCENARIO}] wrk exited with code ${WRK_EXIT}. Output:" >&2
    cat "${WRK_LOG}" >&2
    exit "${WRK_EXIT}"
  fi

  IFS='|' read -r \
    B_EV_ENQ B_EV_QFULL B_EV_SHED B_EV_SHUT \
    B_FL_OK B_FL_FAIL _B_Q_SIZE \
    _B_DEG_LEVEL B_DEG_TO_L1 B_DEG_TO_L2 B_DEG_TO_L0 \
    B_L1_SAMP B_L1_UNSAMP \
    B_MQ_PROD_OK B_MQ_PROD_FAIL \
    B_MQ_CONS_APP B_MQ_CONS_DUP B_MQ_CONS_EMP B_MQ_CONS_RET B_MQ_CONS_MAL \
    B_BP_APP B_BP_DUP B_BP_EMP B_BP_CLICKS <<< "${STATS_PIPELINE_BEFORE}"

  if [ "${SCENARIO}" = "mq-outage" ]; then
    echo "[${SCENARIO}] Waiting up to 10s for RocketMQ consumer catch-up and LEVEL_0 recovery..."
    wait_for_stats_pipeline_settle 10 2 "${CAMPAIGN_ID}" "${B_MQ_CONS_APP}" "${CAMPAIGN_CLICKS_BEFORE}"
  fi

  IFS='|' read -r MYSQL_Q_AFTER MYSQL_SELECT_AFTER MYSQL_INSERT_AFTER <<< "$(get_mysql_counters)"
  REDIS_AFTER="$(get_redis_commands)"
  METRICS_AFTER="$(capture_cache_metrics)"
  RESILIENCE_AFTER="$(capture_resilience_metrics)"
  STATS_PIPELINE_AFTER="$(capture_stats_pipeline_metrics)"
  HOTKEY_AFTER="$(capture_hotkey_metrics)"
  RISK_AFTER="$(capture_risk_metrics)"
  TOP_HOTKEYS_SUMMARY="$(query_top_hotkeys_summary 3)"
  CAMPAIGN_CLICKS_AFTER="$(query_campaign_total_clicks "${CAMPAIGN_ID}")"
  echo "[${SCENARIO}] Post-run counters: MySQL Questions=${MYSQL_Q_AFTER:-N/A}, Com_select=${MYSQL_SELECT_AFTER:-N/A}, Com_insert=${MYSQL_INSERT_AFTER:-N/A}, Redis commands=${REDIS_AFTER:-N/A}, Campaign clicks=${CAMPAIGN_CLICKS_AFTER:-N/A}"

  MYSQL_QPS="$(calc_rate "${MYSQL_Q_BEFORE}" "${MYSQL_Q_AFTER}" "${DURATION}")"
  MYSQL_SELECT_PS="$(calc_rate "${MYSQL_SELECT_BEFORE}" "${MYSQL_SELECT_AFTER}" "${DURATION}")"
  MYSQL_INSERT_PS="$(calc_rate "${MYSQL_INSERT_BEFORE}" "${MYSQL_INSERT_AFTER}" "${DURATION}")"
  REDIS_OPS="$(calc_rate "${REDIS_BEFORE}" "${REDIS_AFTER}" "${DURATION}")"

  IFS='|' read -r \
    B_L1_HIT B_L1_STALE B_L1_MISS B_L1_BYPASS \
    B_BLOOM_PASS B_BLOOM_REJ B_BLOOM_BYPASS B_BLOOM_NR B_BLOOM_CB_OPEN B_BLOOM_ERR \
    B_L2_HIT B_L2_MISS B_L2_BYPASS B_L2_ERR \
    B_SF_LEADER B_SF_COALESCED B_SF_BYPASS \
    B_LOCK_ACQ B_LOCK_CONT B_LOCK_BYPASS B_LOCK_ERR B_LOCK_FB <<< "${METRICS_BEFORE}"
  IFS='|' read -r \
    A_L1_HIT A_L1_STALE A_L1_MISS A_L1_BYPASS \
    A_BLOOM_PASS A_BLOOM_REJ A_BLOOM_BYPASS A_BLOOM_NR A_BLOOM_CB_OPEN A_BLOOM_ERR \
    A_L2_HIT A_L2_MISS A_L2_BYPASS A_L2_ERR \
    A_SF_LEADER A_SF_COALESCED A_SF_BYPASS \
    A_LOCK_ACQ A_LOCK_CONT A_LOCK_BYPASS A_LOCK_ERR A_LOCK_FB <<< "${METRICS_AFTER}"

  IFS='|' read -r \
    B_REF_OK B_REF_EVICT B_REF_COAL B_REF_SKIP_CB B_REF_QFULL B_REF_FAIL \
    B_CB_PERM B_CB_PROBE B_CB_SHORT B_CB_BYPASS \
    B_CB_C2O B_CB_O2HO B_CB_HO2C B_CB_HO2O _B_CB_STATE \
    B_DB_ACQ B_DB_REJ B_DB_INTR B_DB_BYPASS <<< "${RESILIENCE_BEFORE}"
  IFS='|' read -r \
    A_REF_OK A_REF_EVICT A_REF_COAL A_REF_SKIP_CB A_REF_QFULL A_REF_FAIL \
    A_CB_PERM A_CB_PROBE A_CB_SHORT A_CB_BYPASS \
    A_CB_C2O A_CB_O2HO A_CB_HO2C A_CB_HO2O A_CB_STATE \
    A_DB_ACQ A_DB_REJ A_DB_INTR A_DB_BYPASS <<< "${RESILIENCE_AFTER}"

  D_L1_HIT="$(calc_delta "${B_L1_HIT}" "${A_L1_HIT}")"
  D_L1_STALE="$(calc_delta "${B_L1_STALE}" "${A_L1_STALE}")"
  D_L1_MISS="$(calc_delta "${B_L1_MISS}" "${A_L1_MISS}")"
  D_L1_BYPASS="$(calc_delta "${B_L1_BYPASS}" "${A_L1_BYPASS}")"

  D_BLOOM_PASS="$(calc_delta "${B_BLOOM_PASS}" "${A_BLOOM_PASS}")"
  D_BLOOM_REJ="$(calc_delta "${B_BLOOM_REJ}" "${A_BLOOM_REJ}")"
  D_BLOOM_BYPASS="$(calc_delta "${B_BLOOM_BYPASS}" "${A_BLOOM_BYPASS}")"
  D_BLOOM_NR="$(calc_delta "${B_BLOOM_NR}" "${A_BLOOM_NR}")"
  D_BLOOM_CB_OPEN="$(calc_delta "${B_BLOOM_CB_OPEN}" "${A_BLOOM_CB_OPEN}")"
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

  D_REF_OK="$(calc_delta "${B_REF_OK}" "${A_REF_OK}")"
  D_REF_EVICT="$(calc_delta "${B_REF_EVICT}" "${A_REF_EVICT}")"
  D_REF_COAL="$(calc_delta "${B_REF_COAL}" "${A_REF_COAL}")"
  D_REF_SKIP_CB="$(calc_delta "${B_REF_SKIP_CB}" "${A_REF_SKIP_CB}")"
  D_REF_QFULL="$(calc_delta "${B_REF_QFULL}" "${A_REF_QFULL}")"
  D_REF_FAIL="$(calc_delta "${B_REF_FAIL}" "${A_REF_FAIL}")"

  D_CB_PERM="$(calc_delta "${B_CB_PERM}" "${A_CB_PERM}")"
  D_CB_PROBE="$(calc_delta "${B_CB_PROBE}" "${A_CB_PROBE}")"
  D_CB_SHORT="$(calc_delta "${B_CB_SHORT}" "${A_CB_SHORT}")"
  D_CB_BYPASS="$(calc_delta "${B_CB_BYPASS}" "${A_CB_BYPASS}")"

  D_CB_C2O="$(calc_delta "${B_CB_C2O}" "${A_CB_C2O}")"
  D_CB_O2HO="$(calc_delta "${B_CB_O2HO}" "${A_CB_O2HO}")"
  D_CB_HO2C="$(calc_delta "${B_CB_HO2C}" "${A_CB_HO2C}")"
  D_CB_HO2O="$(calc_delta "${B_CB_HO2O}" "${A_CB_HO2O}")"
  CB_END_STATE="$(format_cb_state "${A_CB_STATE}")"

  D_DB_ACQ="$(calc_delta "${B_DB_ACQ}" "${A_DB_ACQ}")"
  D_DB_REJ="$(calc_delta "${B_DB_REJ}" "${A_DB_REJ}")"
  D_DB_INTR="$(calc_delta "${B_DB_INTR}" "${A_DB_INTR}")"
  D_DB_BYPASS="$(calc_delta "${B_DB_BYPASS}" "${A_DB_BYPASS}")"

  IFS='|' read -r \
    A_EV_ENQ A_EV_QFULL A_EV_SHED A_EV_SHUT \
    A_FL_OK A_FL_FAIL _A_Q_SIZE \
    A_DEG_LEVEL A_DEG_TO_L1 A_DEG_TO_L2 A_DEG_TO_L0 \
    A_L1_SAMP A_L1_UNSAMP \
    A_MQ_PROD_OK A_MQ_PROD_FAIL \
    A_MQ_CONS_APP A_MQ_CONS_DUP A_MQ_CONS_EMP A_MQ_CONS_RET A_MQ_CONS_MAL \
    A_BP_APP A_BP_DUP A_BP_EMP A_BP_CLICKS <<< "${STATS_PIPELINE_AFTER}"

  D_EV_ENQ="$(calc_delta "${B_EV_ENQ}" "${A_EV_ENQ}")"
  D_EV_QFULL="$(calc_delta "${B_EV_QFULL}" "${A_EV_QFULL}")"
  D_EV_SHED="$(calc_delta "${B_EV_SHED}" "${A_EV_SHED}")"
  D_EV_SHUT="$(calc_delta "${B_EV_SHUT}" "${A_EV_SHUT}")"
  D_FL_OK="$(calc_delta "${B_FL_OK}" "${A_FL_OK}")"
  D_FL_FAIL="$(calc_delta "${B_FL_FAIL}" "${A_FL_FAIL}")"
  D_DEG_TO_L1="$(calc_delta "${B_DEG_TO_L1}" "${A_DEG_TO_L1}")"
  D_DEG_TO_L2="$(calc_delta "${B_DEG_TO_L2}" "${A_DEG_TO_L2}")"
  D_DEG_TO_L0="$(calc_delta "${B_DEG_TO_L0}" "${A_DEG_TO_L0}")"
  DEG_END_STATE="$(format_degradation_level "${A_DEG_LEVEL}")"
  D_L1_SAMP="$(calc_delta "${B_L1_SAMP}" "${A_L1_SAMP}")"
  D_L1_UNSAMP="$(calc_delta "${B_L1_UNSAMP}" "${A_L1_UNSAMP}")"
  D_MQ_PROD_OK="$(calc_delta "${B_MQ_PROD_OK}" "${A_MQ_PROD_OK}")"
  D_MQ_PROD_FAIL="$(calc_delta "${B_MQ_PROD_FAIL}" "${A_MQ_PROD_FAIL}")"
  D_MQ_CONS_APP="$(calc_delta "${B_MQ_CONS_APP}" "${A_MQ_CONS_APP}")"
  D_MQ_CONS_DUP="$(calc_delta "${B_MQ_CONS_DUP}" "${A_MQ_CONS_DUP}")"
  D_MQ_CONS_EMP="$(calc_delta "${B_MQ_CONS_EMP}" "${A_MQ_CONS_EMP}")"
  D_MQ_CONS_RET="$(calc_delta "${B_MQ_CONS_RET}" "${A_MQ_CONS_RET}")"
  D_MQ_CONS_MAL="$(calc_delta "${B_MQ_CONS_MAL}" "${A_MQ_CONS_MAL}")"
  D_BP_APP="$(calc_delta "${B_BP_APP}" "${A_BP_APP}")"
  D_BP_DUP="$(calc_delta "${B_BP_DUP}" "${A_BP_DUP}")"
  D_BP_EMP="$(calc_delta "${B_BP_EMP}" "${A_BP_EMP}")"
  D_BP_CLICKS="$(calc_delta "${B_BP_CLICKS}" "${A_BP_CLICKS}")"
  D_CAMPAIGN_CLICKS="$(calc_delta "${CAMPAIGN_CLICKS_BEFORE}" "${CAMPAIGN_CLICKS_AFTER}")"

  IFS='|' read -r \
    B_HK_ENQ B_HK_QFULL B_HK_SKIP B_HK_SHUT \
    B_HK_DECAYS \
    B_HK_C2H B_HK_H2COOL B_HK_COOL2H B_HK_COOL2C \
    _B_HK_ACTIVE _B_HK_COOLING _B_HK_TOP1 B_HK_L1_PROMO <<< "${HOTKEY_BEFORE}"
  IFS='|' read -r \
    A_HK_ENQ A_HK_QFULL A_HK_SKIP A_HK_SHUT \
    A_HK_DECAYS \
    A_HK_C2H A_HK_H2COOL A_HK_COOL2H A_HK_COOL2C \
    A_HK_ACTIVE A_HK_COOLING A_HK_TOP1 A_HK_L1_PROMO <<< "${HOTKEY_AFTER}"

  D_HK_ENQ="$(calc_delta "${B_HK_ENQ}" "${A_HK_ENQ}")"
  D_HK_QFULL="$(calc_delta "${B_HK_QFULL}" "${A_HK_QFULL}")"
  D_HK_SKIP="$(calc_delta "${B_HK_SKIP}" "${A_HK_SKIP}")"
  D_HK_SHUT="$(calc_delta "${B_HK_SHUT}" "${A_HK_SHUT}")"
  D_HK_DECAYS="$(calc_delta "${B_HK_DECAYS}" "${A_HK_DECAYS}")"
  D_HK_C2H="$(calc_delta "${B_HK_C2H}" "${A_HK_C2H}")"
  D_HK_H2COOL="$(calc_delta "${B_HK_H2COOL}" "${A_HK_H2COOL}")"
  D_HK_COOL2H="$(calc_delta "${B_HK_COOL2H}" "${A_HK_COOL2H}")"
  D_HK_COOL2C="$(calc_delta "${B_HK_COOL2C}" "${A_HK_COOL2C}")"
  D_HK_L1_PROMO="$(calc_delta "${B_HK_L1_PROMO}" "${A_HK_L1_PROMO}")"
  HK_ACTIVE_END="$(format_int_gauge "${A_HK_ACTIVE}")"
  HK_COOLING_END="$(format_int_gauge "${A_HK_COOLING}")"
  HK_TOP1_END="$(format_int_gauge "${A_HK_TOP1}")"

  HK_SAMPLES_SUMMARY="$(format_tuple "${D_HK_ENQ}" "${D_HK_QFULL}" "${D_HK_SKIP}" "${D_HK_SHUT}")"
  HK_TRANSITIONS_SUMMARY="$(format_tuple "${D_HK_C2H}" "${D_HK_H2COOL}" "${D_HK_COOL2H}" "${D_HK_COOL2C}")"
  HK_ACTIVE_COOLING_SUMMARY="$(format_tuple "${HK_ACTIVE_END}" "${HK_COOLING_END}")"

  IFS='|' read -r B_RISK_BLOCK B_RISK_UNBLOCK B_RISK_REDIR_BLOCKED B_RISK_STALE_REJ _B_RISK_ACTIVE <<< "${RISK_BEFORE}"
  IFS='|' read -r A_RISK_BLOCK A_RISK_UNBLOCK A_RISK_REDIR_BLOCKED A_RISK_STALE_REJ A_RISK_ACTIVE <<< "${RISK_AFTER}"
  D_RISK_BLOCK="$(calc_delta "${B_RISK_BLOCK}" "${A_RISK_BLOCK}")"
  D_RISK_UNBLOCK="$(calc_delta "${B_RISK_UNBLOCK}" "${A_RISK_UNBLOCK}")"
  D_RISK_REDIR_BLOCKED="$(calc_delta "${B_RISK_REDIR_BLOCKED}" "${A_RISK_REDIR_BLOCKED}")"
  D_RISK_STALE_REJ="$(calc_delta "${B_RISK_STALE_REJ}" "${A_RISK_STALE_REJ}")"
  RISK_ACTIVE_END="$(format_int_gauge "${A_RISK_ACTIVE}")"

  ASYNC_EVENTS_SUMMARY="$(format_tuple "${D_EV_ENQ}" "${D_EV_QFULL}" "${D_EV_SHED}" "${D_EV_SHUT}")"
  FLUSHES_SUMMARY="$(format_tuple "${D_FL_OK}" "${D_FL_FAIL}")"
  DEGRADATION_SUMMARY="$(format_tuple "${D_DEG_TO_L1}" "${D_DEG_TO_L2}" "${D_DEG_TO_L0}" "${DEG_END_STATE}")"
  L1_SAMPLED_SUMMARY="$(format_tuple "${D_L1_SAMP}" "${D_L1_UNSAMP}")"
  MQ_PRODUCE_SUMMARY="$(format_tuple "${D_MQ_PROD_OK}" "${D_MQ_PROD_FAIL}")"
  MQ_CONSUME_SUMMARY="$(format_tuple "${D_MQ_CONS_APP}" "${D_MQ_CONS_DUP}" "${D_MQ_CONS_EMP}" "${D_MQ_CONS_RET}" "${D_MQ_CONS_MAL}")"
  BATCH_PERSIST_SUMMARY="$(format_tuple "${D_BP_APP}" "${D_BP_DUP}" "${D_BP_EMP}")"

  L1_HIT_RATE="$(calc_l1_hit_rate "${D_L1_HIT}" "${D_L1_STALE}" "${D_L1_MISS}")"
  L2_HIT_RATE="$(calc_hit_rate "${D_L2_HIT}" "${D_L2_MISS}" "${D_L2_ERR}")"

  L1_SUMMARY="$(format_tuple "${D_L1_HIT}" "${D_L1_STALE}" "${D_L1_MISS}" "${D_L1_BYPASS}")"
  BLOOM_SUMMARY="$(format_tuple "${D_BLOOM_PASS}" "${D_BLOOM_REJ}" "${D_BLOOM_BYPASS}" "${D_BLOOM_NR}" "${D_BLOOM_ERR}")"
  BLOOM_RESILIENCE_SUMMARY="$(format_tuple "${D_BLOOM_PASS}" "${D_BLOOM_REJ}" "${D_BLOOM_BYPASS}" "${D_BLOOM_NR}" "${D_BLOOM_CB_OPEN}" "${D_BLOOM_ERR}")"
  L2_SUMMARY="$(format_tuple "${D_L2_HIT}" "${D_L2_MISS}" "${D_L2_BYPASS}" "${D_L2_ERR}")"
  SF_SUMMARY="$(format_tuple "${D_SF_LEADER}" "${D_SF_COALESCED}" "${D_SF_BYPASS}")"
  LOCK_SUMMARY="$(format_tuple "${D_LOCK_ACQ}" "${D_LOCK_CONT}" "${D_LOCK_BYPASS}" "${D_LOCK_ERR}" "${D_LOCK_FB}")"

  REFRESH_SUMMARY="$(format_tuple "${D_REF_OK}" "${D_REF_EVICT}" "${D_REF_COAL}" "${D_REF_SKIP_CB}" "${D_REF_QFULL}" "${D_REF_FAIL}")"
  CB_CALLS_SUMMARY="$(format_tuple "${D_CB_PERM}" "${D_CB_PROBE}" "${D_CB_SHORT}" "${D_CB_BYPASS}")"
  CB_TRANS_SUMMARY="$(format_tuple "${D_CB_C2O}" "${D_CB_O2HO}" "${D_CB_HO2C}" "${D_CB_HO2O}")"
  DB_LIMITER_SUMMARY="$(format_tuple "${D_DB_ACQ}" "${D_DB_REJ}" "${D_DB_INTR}" "${D_DB_BYPASS}")"

  QPS="$(parse_wrk_field "${WRK_LOG}" '/^Requests\/sec:/ {print $2; exit}')"
  AVG_LAT="$(parse_wrk_field "${WRK_LOG}" '$1 == "Latency" {print $2; exit}')"
  P50="$(parse_wrk_field "${WRK_LOG}" '/Latency Distribution/{f=1; next} f && $1 == "50%" {print $2; exit}')"
  P75="$(parse_wrk_field "${WRK_LOG}" '/Latency Distribution/{f=1; next} f && $1 == "75%" {print $2; exit}')"
  P90="$(parse_wrk_field "${WRK_LOG}" '/Latency Distribution/{f=1; next} f && $1 == "90%" {print $2; exit}')"
  P99="$(parse_wrk_field "${WRK_LOG}" '/Latency Distribution/{f=1; next} f && $1 == "99%" {print $2; exit}')"

  CNT_302="$(parse_status_count "${WRK_LOG}" "STATUS_302")"
  CNT_404="$(parse_status_count "${WRK_LOG}" "STATUS_404")"
  CNT_410="$(parse_status_count "${WRK_LOG}" "STATUS_410")"
  CNT_503="$(parse_status_count "${WRK_LOG}" "STATUS_503")"
  CNT_5XX="$(parse_status_count "${WRK_LOG}" "STATUS_5XX")"
  CNT_OTHER="$(parse_status_count "${WRK_LOG}" "STATUS_OTHER")"
  CNT_VALID_302="$(parse_status_count "${WRK_LOG}" "VALID_302")"
  CNT_VALID_404="$(parse_status_count "${WRK_LOG}" "VALID_404")"
  CNT_VALID_503="$(parse_status_count "${WRK_LOG}" "VALID_503")"
  CNT_MISSING_404="$(parse_status_count "${WRK_LOG}" "MISSING_404")"
  CNT_MISSING_302="$(parse_status_count "${WRK_LOG}" "MISSING_302")"
  CNT_MISSING_503="$(parse_status_count "${WRK_LOG}" "MISSING_503")"
  LUA_SOCK_ERR="$(parse_status_count "${WRK_LOG}" "SOCKET_ERRORS")"

  CNT_302="${CNT_302:-0}"
  CNT_404="${CNT_404:-0}"
  CNT_410="${CNT_410:-0}"
  CNT_503="${CNT_503:-0}"
  CNT_5XX="${CNT_5XX:-0}"
  CNT_OTHER="${CNT_OTHER:-0}"
  CNT_VALID_302="${CNT_VALID_302:-0}"
  CNT_VALID_404="${CNT_VALID_404:-0}"
  CNT_VALID_503="${CNT_VALID_503:-0}"
  CNT_MISSING_404="${CNT_MISSING_404:-0}"
  CNT_MISSING_302="${CNT_MISSING_302:-0}"
  CNT_MISSING_503="${CNT_MISSING_503:-0}"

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
  if [ -z "${SOCKET_ERR_SUM}" ]; then
    SOCKET_ERR_SUM="${LUA_SOCK_ERR:-0}"
  fi

  if [ "${SCENARIO}" = "redis-outage" ]; then
    UNEXPECTED_ERR=$(( CNT_VALID_404 + CNT_MISSING_302 + CNT_410 + CNT_5XX + CNT_OTHER + SOCKET_ERR_SUM ))
    UNEXPECTED_ERR_DETAIL="v404:${CNT_VALID_404}, m302:${CNT_MISSING_302}, 410:${CNT_410}, 5xx:${CNT_5XX}, other:${CNT_OTHER}, sock:${SOCKET_ERR_SUM}"
  elif [ "${SCENARIO}" = "penetration" ]; then
    UNEXPECTED_ERR=$(( CNT_VALID_404 + CNT_MISSING_302 + CNT_410 + CNT_503 + CNT_5XX + CNT_OTHER + SOCKET_ERR_SUM ))
    UNEXPECTED_ERR_DETAIL="v404:${CNT_VALID_404}, m302:${CNT_MISSING_302}, 410:${CNT_410}, 503:${CNT_503}, 5xx:${CNT_5XX}, other:${CNT_OTHER}, sock:${SOCKET_ERR_SUM}"
  elif [ "${SCENARIO}" = "ban-purge" ]; then
    UNEXPECTED_ERR=$(( CNT_404 + CNT_503 + CNT_5XX + CNT_OTHER + SOCKET_ERR_SUM ))
    UNEXPECTED_ERR_DETAIL="404:${CNT_404}, 503:${CNT_503}, 5xx:${CNT_5XX}, other:${CNT_OTHER}, sock:${SOCKET_ERR_SUM}"
  else
    UNEXPECTED_ERR=$(( CNT_404 + CNT_410 + CNT_503 + CNT_5XX + CNT_OTHER + SOCKET_ERR_SUM ))
    UNEXPECTED_ERR_DETAIL="404:${CNT_404}, 410:${CNT_410}, 503:${CNT_503}, 5xx:${CNT_5XX}, other:${CNT_OTHER}, sock:${SOCKET_ERR_SUM}"
  fi

  printf '| `%s` | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s (%s) | %s | %s | %s | %s |\n' \
    "${SCENARIO}" \
    "${QPS:-N/A}" \
    "${AVG_LAT:-N/A}" \
    "${P50:-N/A}" \
    "${P75:-N/A}" \
    "${P90:-N/A}" \
    "${P99:-N/A}" \
    "${CNT_302}" \
    "${CNT_404}" \
    "${CNT_503}" \
    "${UNEXPECTED_ERR}" \
    "${UNEXPECTED_ERR_DETAIL}" \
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

  printf '| `%s` | %s | %s | %s | %s | %s | %s | %s |\n' \
    "${SCENARIO}" \
    "${L1_SUMMARY}" \
    "${REFRESH_SUMMARY}" \
    "${BLOOM_RESILIENCE_SUMMARY}" \
    "${CB_CALLS_SUMMARY}" \
    "${CB_TRANS_SUMMARY}" \
    "${CB_END_STATE}" \
    "${DB_LIMITER_SUMMARY}" >> "${RESILIENCE_SECTION_FILE}"

  printf '| `%s` | %s | %s | %s | %s | %s | %s | %s | %s | %s |\n' \
    "${SCENARIO}" \
    "${ASYNC_EVENTS_SUMMARY}" \
    "${FLUSHES_SUMMARY}" \
    "${DEGRADATION_SUMMARY}" \
    "${L1_SAMPLED_SUMMARY}" \
    "${MQ_PRODUCE_SUMMARY}" \
    "${MQ_CONSUME_SUMMARY}" \
    "${BATCH_PERSIST_SUMMARY}" \
    "${D_BP_CLICKS}" \
    "${D_CAMPAIGN_CLICKS}" >> "${STATS_PIPELINE_SECTION_FILE}"

  printf '| `%s` | %s | %s | %s | %s | %s | %s | %s |\n' \
    "${SCENARIO}" \
    "${HK_SAMPLES_SUMMARY}" \
    "${D_HK_DECAYS}" \
    "${HK_TRANSITIONS_SUMMARY}" \
    "${HK_ACTIVE_COOLING_SUMMARY}" \
    "${HK_TOP1_END}" \
    "${D_HK_L1_PROMO}" \
    "${TOP_HOTKEYS_SUMMARY}" >> "${HOTKEY_SECTION_FILE}"

  if [ "${SCENARIO}" = "mq-outage" ]; then
    MQ_DRILL_FAIL_REASONS=()
    if [ "${MQ_PAUSE_STATUS}" != "ok (paused=true)" ]; then
      MQ_DRILL_FAIL_REASONS+=("pause=${MQ_PAUSE_STATUS:-not_executed}")
    fi
    if [ "${MQ_UNPAUSE_STATUS}" != "ok (paused=false)" ]; then
      MQ_DRILL_FAIL_REASONS+=("unpause=${MQ_UNPAUSE_STATUS:-not_executed}")
    fi
    if ! is_uint "${MQ_PAUSE_EPOCH}" || [ "${MQ_PAUSE_EPOCH}" -lt "${MEASURE_START_EPOCH}" ] || [ "${MQ_PAUSE_EPOCH}" -gt "${MEASURE_END_EPOCH}" ]; then
      MQ_DRILL_FAIL_REASONS+=("pause_outside_measurement_window")
    fi
    if ! is_uint "${MQ_UNPAUSE_EPOCH}" || [ "${MQ_UNPAUSE_EPOCH}" -lt "${MEASURE_START_EPOCH}" ] || [ "${MQ_UNPAUSE_EPOCH}" -gt "${MEASURE_END_EPOCH}" ]; then
      MQ_DRILL_FAIL_REASONS+=("unpause_outside_measurement_window")
    fi
    if is_uint "${MQ_PAUSE_EPOCH}" && is_uint "${MQ_UNPAUSE_EPOCH}" && [ "${MQ_UNPAUSE_EPOCH}" -lt "${MQ_PAUSE_EPOCH}" ]; then
      MQ_DRILL_FAIL_REASONS+=("unpause_preceded_pause")
    fi
    if [ "${MQ_FAULT_INJECTOR_EXIT}" -ne 0 ] && [ "${#MQ_DRILL_FAIL_REASONS[@]}" -eq 0 ]; then
      MQ_DRILL_FAIL_REASONS+=("injector_exit=${MQ_FAULT_INJECTOR_EXIT}")
    fi
    if [ "${UNEXPECTED_ERR}" -ne 0 ]; then
      MQ_DRILL_FAIL_REASONS+=("unexpected_errors=${UNEXPECTED_ERR}")
    fi
    if ! is_uint "${D_MQ_PROD_FAIL}" || [ "${D_MQ_PROD_FAIL}" -lt 3 ]; then
      MQ_DRILL_FAIL_REASONS+=("mq_produce_failed=${D_MQ_PROD_FAIL} (<3)")
    fi
    if ! is_uint "${D_DEG_TO_L2}" || [ "${D_DEG_TO_L2}" -lt 1 ]; then
      MQ_DRILL_FAIL_REASONS+=("degradation_to_level2=${D_DEG_TO_L2} (<1)")
    fi
    if ! is_uint "${D_EV_SHED}" || [ "${D_EV_SHED}" -le 0 ]; then
      MQ_DRILL_FAIL_REASONS+=("dropped_degraded=${D_EV_SHED} (<=0)")
    fi
    DEG_END_CODE=""
    if is_number "${A_DEG_LEVEL}"; then
      DEG_END_CODE="$(awk -v v="${A_DEG_LEVEL}" 'BEGIN { printf "%.0f", v }')"
    fi
    if [ "${DEG_END_CODE}" != "0" ]; then
      MQ_DRILL_FAIL_REASONS+=("degradation_level_end=${DEG_END_STATE} (!=LEVEL_0)")
    fi
    if ! is_uint "${D_MQ_CONS_APP}" || [ "${D_MQ_CONS_APP}" -le 0 ]; then
      MQ_DRILL_FAIL_REASONS+=("mq_consume_applied=${D_MQ_CONS_APP} (<=0)")
    fi
    if ! is_uint "${D_CAMPAIGN_CLICKS}" || [ "${D_CAMPAIGN_CLICKS}" -le 0 ]; then
      MQ_DRILL_FAIL_REASONS+=("campaign_stats_delta=${D_CAMPAIGN_CLICKS} (<=0)")
    fi

    if [ "${#MQ_DRILL_FAIL_REASONS[@]}" -eq 0 ]; then
      MQ_DRILL_VALIDATION="PASSED"
      echo "[${SCENARIO}] Drill Validation: PASSED (produce_failed=${D_MQ_PROD_FAIL}, to_level2=${D_DEG_TO_L2}, dropped_degraded=${D_EV_SHED}, end_level=${DEG_END_STATE}, consume_applied=${D_MQ_CONS_APP}, campaign_stats_delta=${D_CAMPAIGN_CLICKS})"
    else
      MQ_DRILL_REASON_TEXT="$(IFS='; '; printf '%s' "${MQ_DRILL_FAIL_REASONS[*]}")"
      MQ_DRILL_VALIDATION="FAILED (${MQ_DRILL_REASON_TEXT})"
      FAILED_DRILLS+=("mq-outage fault drill validation failed: ${MQ_DRILL_REASON_TEXT}")
      BENCH_EXIT_CODE=1
      echo "[${SCENARIO}] Error: Drill Validation: FAILED (${MQ_DRILL_REASON_TEXT}). Diagnostic summary and artifacts will still be written before exiting non-zero." >&2
    fi

    {
      printf '| `%s` (`%s`) | %ss (req: %ss) | %ss (req: %ss) | %ss | %s | %s (%s) | %s (%s) | %s | %s |\n' \
        "${MQ_CNAME_FOR_OUTAGE}" \
        "${MQ_CID_FOR_OUTAGE:0:12}" \
        "${EFF_FAULT_DELAY}" "${FAULT_DELAY}" \
        "${EFF_FAULT_DURATION}" "${FAULT_DURATION}" \
        "${EFF_FAULT_RECOVERY}" \
        "${MEASURE_START_UTC}" \
        "${MQ_PAUSE_UTC:-N/A}" "${MQ_PAUSE_STATUS:-not_executed}" \
        "${MQ_UNPAUSE_UTC:-N/A}" "${MQ_UNPAUSE_STATUS:-not_executed}" \
        "${MEASURE_END_UTC}" \
        "${MQ_DRILL_VALIDATION}"
    } >> "${MQ_FAULT_TIMELINE_SECTION_FILE}"
  elif [ "${SCENARIO}" = "ban-purge" ]; then
    BP_END_HOT="$(count_codes_still_hot "${BAN_PURGE_HOT_CODES[@]}")"
    BP_FIRST_302="$(parse_status_count "${WRK_LOG}" "FIRST_302_EPOCH")"
    BP_LAST_302="$(parse_status_count "${WRK_LOG}" "LAST_302_EPOCH")"
    BP_LAST_410="$(parse_status_count "${WRK_LOG}" "LAST_410_EPOCH")"
    BP_CUTOFF="N/A"
    BP_FAIL_REASONS=()
    if [ "${BAN_PURGE_DRILL_EXIT:-0}" -ne 0 ]; then
      BP_FAIL_REASONS+=("drill_exit=${BAN_PURGE_DRILL_EXIT}")
    fi
    if [ "${BP_BAN_HTTP_STATUS}" != "200" ]; then
      BP_FAIL_REASONS+=("ban_http_status=${BP_BAN_HTTP_STATUS:-0} (!=200)")
    fi
    if ! is_uint "${BP_BAN_VERSION}" || [ "${BP_BAN_VERSION}" -lt 1 ]; then
      BP_FAIL_REASONS+=("ban_version=${BP_BAN_VERSION:-0} (<1)")
    fi
    if [ "${BP_PROBE_TOTAL}" != "100" ] || [ "${BP_PROBE_410}" != "100" ] || [ "${BP_PROBE_302_LEAKS}" != "0" ]; then
      BP_FAIL_REASONS+=("post_ban_probe=410:${BP_PROBE_410:-0}/total:${BP_PROBE_TOTAL:-0}/302_leaks:${BP_PROBE_302_LEAKS:-?}/other:${BP_PROBE_OTHER:-?}")
    fi
    if ! is_uint "${CNT_302}" || [ "${CNT_302}" -le 0 ]; then
      BP_FAIL_REASONS+=("wrk_http_302=${CNT_302} (<=0)")
    fi
    if ! is_uint "${CNT_410}" || [ "${CNT_410}" -le 0 ]; then
      BP_FAIL_REASONS+=("wrk_http_410=${CNT_410} (<=0)")
    fi
    if ! is_uint "${BP_BAN_COMPLETED_EPOCH}" || [ "${BP_BAN_COMPLETED_EPOCH}" -le 0 ]; then
      BP_FAIL_REASONS+=("invalid_ban_completed_epoch=${BP_BAN_COMPLETED_EPOCH:-N/A}")
    else
      # os.time() has second precision. Allow the completion second and one
      # full second for in-flight responses, then require live 410 coverage.
      BP_CUTOFF=$(( BP_BAN_COMPLETED_EPOCH + 2 ))
      if ! is_uint "${BP_FIRST_302}" || [ "${BP_FIRST_302}" -le 0 ] || [ "${BP_FIRST_302}" -ge "${BP_BAN_COMPLETED_EPOCH}" ]; then
        BP_FAIL_REASONS+=("no_pre_ban_wrk_302")
      fi
      if ! is_uint "${BP_LAST_302}" || [ "${BP_LAST_302}" -le 0 ]; then
        BP_FAIL_REASONS+=("invalid_last_wrk_302=${BP_LAST_302:-N/A}")
      elif [ "${BP_LAST_302}" -ge "${BP_CUTOFF}" ]; then
        BP_FAIL_REASONS+=("post_ban_wrk_302_leak=${BP_LAST_302} (cutoff=${BP_CUTOFF})")
      fi
      if ! is_uint "${BP_LAST_410}" || [ "${BP_LAST_410}" -lt "${BP_CUTOFF}" ]; then
        BP_FAIL_REASONS+=("no_wrk_410_after_cutoff=${BP_CUTOFF}")
      fi
    fi
    if [ "${UNEXPECTED_ERR}" -ne 0 ]; then
      BP_FAIL_REASONS+=("unexpected_errors=${UNEXPECTED_ERR}")
    fi
    if ! is_uint "${D_RISK_REDIR_BLOCKED}" || [ "${D_RISK_REDIR_BLOCKED}" -le 0 ]; then
      BP_FAIL_REASONS+=("risk_redirect_blocked=${D_RISK_REDIR_BLOCKED} (<=0)")
    fi
    if ! is_uint "${BP_PRE_BAN_HOT}" || [ "${BP_PRE_BAN_HOT}" -le 0 ]; then
      BP_FAIL_REASONS+=("pre_ban_hot_codes=${BP_PRE_BAN_HOT:-N/A} (<=0)")
    fi
    if ! is_uint "${BP_POST_BAN_HOT}" || [ "${BP_POST_BAN_HOT}" -ne 0 ]; then
      BP_FAIL_REASONS+=("post_ban_codes_still_hot=${BP_POST_BAN_HOT:-N/A} (!=0)")
    fi
    if ! is_uint "${BP_END_HOT}" || [ "${BP_END_HOT}" -ne 0 ]; then
      BP_FAIL_REASONS+=("end_codes_still_hot=${BP_END_HOT:-N/A} (!=0)")
    fi

    if [ "${#BP_FAIL_REASONS[@]}" -eq 0 ]; then
      BP_DRILL_VALIDATION="PASSED"
      echo "[${SCENARIO}] Drill Validation: PASSED (ban_http=${BP_BAN_HTTP_STATUS}, ban_version=${BP_BAN_VERSION}, probe_410=${BP_PROBE_410}/${BP_PROBE_TOTAL}, 302_leaks=${BP_PROBE_302_LEAKS}, wrk_302=${CNT_302}, wrk_410=${CNT_410}, risk_blocked=${D_RISK_REDIR_BLOCKED}, hot_end=${BP_END_HOT})"
    else
      BP_REASON_TEXT="$(IFS='; '; printf '%s' "${BP_FAIL_REASONS[*]}")"
      BP_DRILL_VALIDATION="FAILED (${BP_REASON_TEXT})"
      FAILED_DRILLS+=("ban-purge risk-control drill validation failed: ${BP_REASON_TEXT}")
      BENCH_EXIT_CODE=1
      echo "[${SCENARIO}] Error: Drill Validation: FAILED (${BP_REASON_TEXT}). Diagnostic summary and artifacts will still be written before exiting non-zero." >&2
    fi

    {
      printf '| `%s` | %ss | HTTP %s / v%s / %sms | %s | %s / %s / %s | %s / %s | %s / %s / %s | %s / %s / %s / %s | %s -> %s (end: %s) | %s |\n' \
        "${CAMPAIGN_ID}" \
        "${EFF_BAN_DELAY}" \
        "${BP_BAN_HTTP_STATUS:-0}" "${BP_BAN_VERSION:-0}" "${BP_BAN_LATENCY_MS:-0}" \
        "${BP_BAN_COMPLETED_UTC:-N/A}" \
        "${BP_PROBE_410:-0}" "${BP_PROBE_302_LEAKS:-0}" "${BP_PROBE_TOTAL:-0}" \
        "${CNT_302}" "${CNT_410}" \
        "${BP_LAST_302:-N/A}" "${BP_CUTOFF}" "${BP_LAST_410:-N/A}" \
        "${D_RISK_BLOCK}" "${D_RISK_REDIR_BLOCKED}" "${D_RISK_STALE_REJ}" "${RISK_ACTIVE_END}" \
        "${BP_PRE_BAN_HOT:-N/A}" "${BP_POST_BAN_HOT:-N/A}" "${BP_END_HOT:-N/A}" \
        "${BP_DRILL_VALIDATION}"
    } >> "${BAN_PURGE_SECTION_FILE}"

    # Unblock campaign back to ACTIVE after recording all post-ban metrics so subsequent runs start cleanly
    if command -v curl >/dev/null 2>&1; then
      curl -fsS -o /dev/null --connect-timeout 3 --max-time 5 \
        -X POST -H "Content-Type: application/json" \
        -d '{"targetStatus":"ACTIVE"}' \
        "${BASE_URL%/}/api/campaigns/${CAMPAIGN_ID}/unblock" 2>/dev/null || true
    fi
  fi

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
  printf '| Scenario | L1 Hit Rate | L1 (fresh / stale / miss / bypass) | Bloom (pass / rej / bypass / nr / err) | L2 Hit Rate | L2 (hit / miss / bypass / err) | Singleflight (leader / coalesced / bypass) | Dist Lock (acq / cont / bypass / err / fb) | Invalidation Waves |\n'
  printf '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n'
  cat "${TELEMETRY_SECTION_FILE}"

  printf '\n## v0.3.0 Resilience & Protection Telemetry\n\n'
  printf '| Scenario | L1 (fresh / stale / miss / bypass) | L1 Refresh (ok / evict / coal / skip_cb / qfull / fail) | Bloom (pass / rej / bypass / nr / cb_open / err) | Redis CB Calls (perm / probe / short / bypass) | Redis CB Transitions (C->O / O->HO / HO->C / HO->O) | Redis CB End State | DB Backsource Limiter (acq / rej / intr / bypass) |\n'
  printf '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n'
  cat "${RESILIENCE_SECTION_FILE}"

  printf '\n## v0.4.0 Async Stats & RocketMQ Pipeline Telemetry\n\n'
  printf '| Scenario | Async Events (enq / qfull / shed / shut) | Flushes (ok / fail) | Degradation (toL1 / toL2 / toL0 / end) | L1 Sampled (samp / unsamp) | MQ Produce (ok / fail) | MQ Consume (app / dup / emp / ret / mal) | Batch Persist (app / dup / emp) | Clicks Persisted | Campaign Stats Delta |\n'
  printf '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n'
  cat "${STATS_PIPELINE_SECTION_FILE}"

  printf '\n## v0.5.0 Hotkey Detection & Auto-Promotion Telemetry\n\n'
  printf '| Scenario | Hotkey Samples (enq / qfull / skip / shut) | Decays | State Transitions (C->H / H->Cool / Cool->H / Cool->C) | Active / Cooling End | Top1 Count End | L1 Hot Promotions | Top Detected Hotkeys |\n'
  printf '| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |\n'
  cat "${HOTKEY_SECTION_FILE}"

  if [ -s "${FAULT_TIMELINE_SECTION_FILE}" ]; then
    printf '\n## Fault Injection Timeline (`redis-outage`)\n\n'
    printf '| Redis Container | Fault Delay | Fault Duration | Recovery Window | Measurement Start | Redis Paused | Redis Unpaused | Measurement End | Drill Validation |\n'
    printf '| --- | ---: | ---: | ---: | --- | --- | --- | --- | --- |\n'
    cat "${FAULT_TIMELINE_SECTION_FILE}"
  fi

  if [ -s "${MQ_FAULT_TIMELINE_SECTION_FILE}" ]; then
    printf '\n## Fault Injection Timeline (`mq-outage`)\n\n'
    printf '| RocketMQ Broker Container | Fault Delay | Fault Duration | Recovery Window | Measurement Start | Broker Paused | Broker Unpaused | Measurement End | Drill Validation |\n'
    printf '| --- | ---: | ---: | ---: | --- | --- | --- | --- | --- |\n'
    cat "${MQ_FAULT_TIMELINE_SECTION_FILE}"
  fi

  if [ -s "${BAN_PURGE_SECTION_FILE}" ]; then
    printf '\n## Risk-Control Ban & Purge Timeline (`ban-purge`)\n\n'
    printf '| Campaign ID | Ban Delay | Block API (HTTP / Version / Latency) | Ban Completed | Post-Ban Probe (410 / 302 Leaks / Total) | wrk Live (302 / 410) | Epoch seconds (last 302 / cutoff / last 410) | Risk Metrics (block / blocked_410 / stale_rej / active_end) | Hotkeys (pre -> post / end) | Drill Validation |\n'
    printf '| --- | ---: | --- | --- | ---: | ---: | ---: | ---: | ---: | --- |\n'
    cat "${BAN_PURGE_SECTION_FILE}"
  fi

  printf '\n## Container Resource Snapshots (`docker stats --no-stream`)\n\n'
  cat "${STATS_SECTION_FILE}"

  printf '## Notes\n\n'
  printf -- '- For `uniform`, `hotkey`, `zipf`, `breakdown`, and `mq-outage`, expected HTTP status is `302`; `Unexpected Errors = 404 + 410 + 503 + 5xx(non-503) + other + socket_errors`.\n'
  printf -- '- For `penetration`, expected HTTP statuses are `VALID_302` (90%% valid codes) and `MISSING_404` (10%% synthetic missing codes); `Unexpected Errors = VALID_404 + MISSING_302 + 410 + 503 + 5xx(non-503) + other + socket_errors`.\n'
  printf -- '- For `redis-outage`, warmup hits only the top `HOT_COUNT` codes (default `50`) so cold tail codes remain uncached in L1; `VALID_302` (warmed hot set & valid cold links), `MISSING_404` (synthetic missing codes), and `VALID_503`/`MISSING_503` (controlled DB backsource load shedding) are tracked separately from `Unexpected Errors = VALID_404 + MISSING_302 + 410 + 5xx(non-503) + other + socket_errors`.\n'
  printf -- '- For `mq-outage`, `rocketmq-broker` is paused mid-run (`docker pause`) and unpaused after `--fault-duration` seconds; Drill Validation requires `Unexpected Errors == 0`, `mq_produce_failed >= 3`, `degradation_to_level2 >= 1`, `dropped_degraded > 0`, `degradation_level_end == LEVEL_0`, `mq_consume_applied > 0`, and `campaign_stats_delta > 0` after up to 10s post-run catch-up.\n'
  printf -- '- For `ban-purge`, at least one target must be hot before the block and zero after the probe and at the end. The block must return HTTP 200 with `banVersion >= 1`, all 100 immediate probes must return the expected 410, `risk_redirect_blocked` must increase, and unexpected errors must be zero.\n'
  printf -- '- Live `ban-purge` traffic must include a 302 before the block completion second. The completion second and the next full second allow in-flight responses. From the cutoff (completion epoch + 2) onward, wrk must see at least one 410 and zero 302s.\n'
  printf -- '- During `breakdown`, warmup runs cleanly without invalidation; during measurement only, top `HOT_COUNT` hotspot links are invalidated every `--breakdown-interval` seconds via `PATCH /api/tracking-links/{id}/status` (`{"status":"ACTIVE"}`, evicting both L2 Redis and L1 Caffeine via `AFTER_COMMIT`) when `--meta-file` provides full `hotLinks` coverage for all `HOT_COUNT` codes, or via `redis-cli DEL cl:route:{code}` fallback when `--meta-file` is omitted. Invalidation waves are recorded as `full / partial` (plus `failed` when non-zero).\n'
  printf -- '- `L1 Hit Rate` counts `(fresh + stale) / (fresh + stale + miss)` on `v0.3.0+` images (falling back cleanly to `fresh / (fresh + miss)` when `result:stale_hit` is unavailable on older `v0.2.0` images).\n'
  printf -- '- `MySQL QPS`, `MySQL SELECT/s`, and `MySQL INSERT/s` are computed from `SHOW GLOBAL STATUS` deltas (`Questions`, `Com_select`, `Com_insert`) divided by `--duration`.\n'
  printf -- '- `Redis OPS` is computed from `INFO stats` (`total_commands_processed`) delta divided by `--duration`.\n'
  printf -- '- `Cache & Coalescing Telemetry`, `v0.3.0 Resilience & Protection Telemetry`, `v0.4.0 Async Stats & RocketMQ Pipeline Telemetry`, and `v0.5.0 Hotkey Detection & Auto-Promotion Telemetry` report Micrometer counter deltas (plus end-of-scenario gauges, `GET /api/campaigns/{id}/stats` click delta, and `GET /api/hotkeys?limit=3`) from `/actuator/metrics/*`; older images without a meter, tag, or endpoint gracefully display `N/A`.\n'
} >> "${SUMMARY_FILE}"

rm -f "${STATS_SECTION_FILE}" "${TELEMETRY_SECTION_FILE}" "${RESILIENCE_SECTION_FILE}" "${STATS_PIPELINE_SECTION_FILE}" "${HOTKEY_SECTION_FILE}" "${FAULT_TIMELINE_SECTION_FILE}" "${MQ_FAULT_TIMELINE_SECTION_FILE}" "${BAN_PURGE_SECTION_FILE}"
STATS_SECTION_FILE=""
TELEMETRY_SECTION_FILE=""
RESILIENCE_SECTION_FILE=""
STATS_PIPELINE_SECTION_FILE=""
HOTKEY_SECTION_FILE=""
FAULT_TIMELINE_SECTION_FILE=""
MQ_FAULT_TIMELINE_SECTION_FILE=""
BAN_PURGE_SECTION_FILE=""

echo ""
echo "=== Benchmark Summary (${SUMMARY_FILE}) ==="
cat "${SUMMARY_FILE}"

if [ "${BENCH_EXIT_CODE}" -ne 0 ]; then
  for fail_msg in "${FAILED_DRILLS[@]}"; do
    echo "Error: ${fail_msg}" >&2
  done
  exit "${BENCH_EXIT_CODE}"
fi
