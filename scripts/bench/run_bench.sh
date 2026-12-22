#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

BASE_URL="http://127.0.0.1:8080"
CODES_FILE="short_codes.txt"
SCENARIOS="uniform,hotkey"
THREADS="4"
CONNECTIONS="100"
WARMUP="10"
DURATION="30"
COMPOSE_FILE="${SCRIPT_DIR}/docker-compose.bench.yaml"
IMAGE_TAG="unknown"
OUTPUT_DIR="bench-results"
HOT_COUNT="${HOT_COUNT:-2}"

usage() {
  cat <<'EOF'
Usage: run_bench.sh [options]

Options:
  --base-url <url>          Target app base URL (default: http://127.0.0.1:8080)
  --codes-file <path>       Path to seeded short codes file (default: short_codes.txt)
  --scenarios <list>        Comma-separated scenarios: uniform,hotkey,penetration (default: uniform,hotkey)
  --threads <n>             wrk threads (default: 4)
  --connections <n>         wrk concurrent connections (default: 100)
  --warmup <sec>            Warmup duration in seconds (default: 10)
  --duration <sec>          Formal sampling duration in seconds (default: 30)
  --compose-file <path>     Docker Compose file for MySQL/Redis/app metrics (default: scripts/bench/docker-compose.bench.yaml)
  --image-tag <tag>         Image tag label recorded in summary report (default: unknown)
  --output-dir <dir>        Directory for raw logs and summary.md (default: bench-results)
  --hot-count <n>           Number of hot short codes for hotkey/penetration (default: 2)
  -h, --help                Show this help message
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
    uniform|hotkey|penetration) ;;
    *)
      echo "Error: unsupported scenario '${scenario}'. Allowed: uniform, hotkey, penetration." >&2
      exit 1
      ;;
  esac
  if [ ! -f "${SCRIPT_DIR}/${scenario}.lua" ]; then
    echo "Error: Lua script not found: ${SCRIPT_DIR}/${scenario}.lua" >&2
    exit 1
  fi
done

mkdir -p "${OUTPUT_DIR}"

get_mysql_questions() {
  if [ ! -f "${COMPOSE_FILE}" ] || ! command -v docker >/dev/null 2>&1; then
    printf ''
    return 0
  fi
  docker compose -f "${COMPOSE_FILE}" exec -T mysql sh -c \
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -h 127.0.0.1 -uroot -N -B -e "SHOW GLOBAL STATUS LIKE '\''Questions'\'';"' \
    2>/dev/null | tr -d '\r' | awk '$1 == "Questions" {print $2; exit}' || true
}

get_redis_commands() {
  if [ ! -f "${COMPOSE_FILE}" ] || ! command -v docker >/dev/null 2>&1; then
    printf ''
    return 0
  fi
  docker compose -f "${COMPOSE_FILE}" exec -T redis redis-cli INFO stats \
    2>/dev/null | tr -d '\r' | awk -F: '$1 == "total_commands_processed" {print $2; exit}' || true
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
RUN_TIMESTAMP_UTC="$(date -u '+%Y-%m-%d %H:%M:%S UTC')"

: > "${STATS_SECTION_FILE}"

{
  printf '# Benchmark Summary\n\n'
  printf -- '- **Timestamp**: %s\n' "${RUN_TIMESTAMP_UTC}"
  printf -- '- **Image Tag**: `%s`\n' "${IMAGE_TAG}"
  printf -- '- **Target Base URL**: `%s`\n' "${BASE_URL}"
  printf -- '- **Seeded Short Codes**: `%s` (`HOT_COUNT=%s`)\n' "${CODE_COUNT}" "${HOT_COUNT}"
  printf -- '- **wrk Profile**: threads=`%s`, connections=`%s`, warmup=`%ss`, duration=`%ss`\n' \
    "${THREADS}" "${CONNECTIONS}" "${WARMUP}" "${DURATION}"
  printf -- '- **Scenarios**: `%s`\n\n' "${SCENARIOS}"

  printf '## Throughput, Latency & Storage Load\n\n'
  printf '| Scenario | QPS (req/s) | Avg Latency | P50 | P75 | P90 | P99 | HTTP 302 | HTTP 404 | Unexpected Errors | MySQL QPS | Redis OPS |\n'
  printf '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n'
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

  MYSQL_BEFORE="$(get_mysql_questions)"
  REDIS_BEFORE="$(get_redis_commands)"
  echo "[${SCENARIO}] Pre-run counters: MySQL Questions=${MYSQL_BEFORE:-N/A}, Redis commands=${REDIS_BEFORE:-N/A}"

  STATS_DELAY=$(( DURATION > 2 ? DURATION / 2 : 1 ))
  capture_docker_stats_snapshot "${STATS_FILE}" "${STATS_DELAY}" &
  STATS_PID=$!

  echo "[${SCENARIO}] Measuring (${DURATION}s, -t${THREADS} -c${CONNECTIONS})..."
  WRK_EXIT=0
  SHORT_CODES_FILE="${CODES_FILE}" HOT_COUNT="${HOT_COUNT}" \
    wrk -t"${THREADS}" -c"${CONNECTIONS}" -d"${DURATION}s" --latency -s "${LUA_SCRIPT}" "${BASE_URL}" \
    > "${WRK_LOG}" 2>&1 || WRK_EXIT=$?

  wait "${STATS_PID}" 2>/dev/null || true

  if [ "${WRK_EXIT}" -ne 0 ]; then
    echo "[${SCENARIO}] wrk exited with code ${WRK_EXIT}. Output:" >&2
    cat "${WRK_LOG}" >&2
    exit "${WRK_EXIT}"
  fi

  MYSQL_AFTER="$(get_mysql_questions)"
  REDIS_AFTER="$(get_redis_commands)"
  echo "[${SCENARIO}] Post-run counters: MySQL Questions=${MYSQL_AFTER:-N/A}, Redis commands=${REDIS_AFTER:-N/A}"

  MYSQL_QPS="$(calc_rate "${MYSQL_BEFORE}" "${MYSQL_AFTER}" "${DURATION}")"
  REDIS_OPS="$(calc_rate "${REDIS_BEFORE}" "${REDIS_AFTER}" "${DURATION}")"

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

  printf '| `%s` | %s | %s | %s | %s | %s | %s | %s | %s | %s (410:%s, 5xx:%s, other:%s, sock:%s) | %s | %s |\n' \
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
    "${REDIS_OPS}" >> "${SUMMARY_FILE}"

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
  printf '\n## Container Resource Snapshots (`docker stats --no-stream`)\n\n'
  cat "${STATS_SECTION_FILE}"
  printf '## Notes\n\n'
  printf -- '- For `uniform` and `hotkey`, expected HTTP status is `302`; `Unexpected Errors = 404 + 410 + 5xx + other + socket_errors`.\n'
  printf -- '- For `penetration`, expected HTTP statuses are `302` (90%% valid codes) and `404` (10%% synthetic missing codes); `Unexpected Errors = 410 + 5xx + other + socket_errors`.\n'
  printf -- '- `MySQL QPS` is computed from `SHOW GLOBAL STATUS LIKE '\''Questions'\''` delta divided by `--duration`.\n'
  printf -- '- `Redis OPS` is computed from `INFO stats` (`total_commands_processed`) delta divided by `--duration`.\n'
} >> "${SUMMARY_FILE}"

rm -f "${STATS_SECTION_FILE}"

echo ""
echo "=== Benchmark Summary (${SUMMARY_FILE}) ==="
cat "${SUMMARY_FILE}"
