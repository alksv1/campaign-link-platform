-- wrk Lua script: Experiment 5 (ban-purge) focused hot-code traffic.
-- Continuously hits the leading HOT_COUNT short codes (default: 2) belonging to the seeded
-- campaign so they promote to HOT_L1 (120s extended logical TTL) during warmup, then cleanly
-- tracks live mid-load transition from HTTP 302 (pre-ban) to HTTP 410 (post-ban).
-- Environment variables:
--   SHORT_CODES_FILE : path to newline-delimited short codes file (default: short_codes.txt)
--   HOT_COUNT        : number of leading hot short codes to target (default: 2)

local counter = 1
local threads = {}

local codes = {}
local hot_count = 2
local req_seq = 0

local function load_codes(path)
  local file, err = io.open(path, "r")
  if not file then
    error("Failed to open SHORT_CODES_FILE (" .. tostring(path) .. "): " .. tostring(err))
  end

  local list = {}
  for line in file:lines() do
    local trimmed = line:gsub("[\r\n]", ""):match("^%s*(.-)%s*$")
    if trimmed and #trimmed > 0 then
      list[#list + 1] = trimmed
    end
  end
  file:close()

  if #list == 0 then
    error("SHORT_CODES_FILE is empty: " .. tostring(path))
  end
  return list
end

function setup(thread)
  thread:set("id", counter)
  threads[counter] = thread
  counter = counter + 1
end

function init(args)
  local codes_file = os.getenv("SHORT_CODES_FILE")
  if not codes_file or #codes_file == 0 then
    codes_file = "short_codes.txt"
  end

  codes = load_codes(codes_file)
  local parsed_hot = tonumber(os.getenv("HOT_COUNT")) or 2
  parsed_hot = math.floor(parsed_hot)
  if parsed_hot < 1 then
    parsed_hot = 1
  end
  if parsed_hot > #codes then
    parsed_hot = #codes
  end
  hot_count = parsed_hot
  req_seq = (id or 1) - 1

  wrk.headers["User-Agent"] = "CampaignLink-Bench-BanPurge/1.0"
  wrk.headers["Referer"] = "https://bench.example.com/ban-purge"

  status_302 = 0
  first_302_epoch = 0
  last_302_epoch = 0
  last_410_epoch = 0
  status_404 = 0
  status_410 = 0
  status_503 = 0
  status_5xx = 0
  status_other = 0
  total_responses = 0
end

function request()
  req_seq = req_seq + 1
  local idx = ((req_seq - 1) % hot_count) + 1
  return wrk.format("GET", "/r/" .. codes[idx])
end

function response(status, headers, body)
  total_responses = total_responses + 1
  if status == 302 then
    -- Compare response times with the actual block completion in run_bench.sh.
    -- The last 302 is sufficient to detect even one redirect past the cutoff.
    last_302_epoch = os.time()
    if status_302 == 0 then
      first_302_epoch = last_302_epoch
    end
    status_302 = status_302 + 1
  elseif status == 404 then
    status_404 = status_404 + 1
  elseif status == 410 then
    last_410_epoch = os.time()
    status_410 = status_410 + 1
  elseif status == 503 then
    status_503 = status_503 + 1
  elseif status >= 500 and status < 600 then
    status_5xx = status_5xx + 1
  else
    status_other = status_other + 1
  end
end

function done(summary, latency, requests)
  local first_302 = 0
  local last_302 = 0
  local last_410 = 0
  local sum_302 = 0
  local sum_404 = 0
  local sum_410 = 0
  local sum_503 = 0
  local sum_5xx = 0
  local sum_other = 0
  local sum_total = 0

  for _, thread in ipairs(threads) do
    local first = thread:get("first_302_epoch") or 0
    if first > 0 and (first_302 == 0 or first < first_302) then
      first_302 = first
    end
    last_302 = math.max(last_302, thread:get("last_302_epoch") or 0)
    last_410 = math.max(last_410, thread:get("last_410_epoch") or 0)
    sum_302 = sum_302 + (thread:get("status_302") or 0)
    sum_404 = sum_404 + (thread:get("status_404") or 0)
    sum_410 = sum_410 + (thread:get("status_410") or 0)
    sum_503 = sum_503 + (thread:get("status_503") or 0)
    sum_5xx = sum_5xx + (thread:get("status_5xx") or 0)
    sum_other = sum_other + (thread:get("status_other") or 0)
    sum_total = sum_total + (thread:get("total_responses") or 0)
  end

  print("--- BENCH_STATUS_COUNTS ---")
  print("SCENARIO=ban-purge")
  print("FIRST_302_EPOCH=" .. tostring(first_302))
  print("LAST_302_EPOCH=" .. tostring(last_302))
  print("LAST_410_EPOCH=" .. tostring(last_410))
  print("STATUS_302=" .. tostring(sum_302))
  print("STATUS_404=" .. tostring(sum_404))
  print("STATUS_410=" .. tostring(sum_410))
  print("STATUS_503=" .. tostring(sum_503))
  print("STATUS_5XX=" .. tostring(sum_5xx))
  print("STATUS_OTHER=" .. tostring(sum_other))
  print("TOTAL_RESPONSES=" .. tostring(sum_total))
  print("--- END_BENCH_STATUS_COUNTS ---")
end
