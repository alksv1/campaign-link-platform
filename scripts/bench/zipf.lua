-- wrk Lua script: Zipf skewed traffic (default s=1.2) across all seeded short codes.
-- Precomputes the exact discrete Zipf(s) CDF over the loaded short codes list so top keys
-- receive heavy concentration (~53%+ for top-10 at N=1000, s=1.2) while long-tail codes
-- continue to be sampled continuously.
-- Environment variables:
--   SHORT_CODES_FILE : path to newline-delimited short codes file (default: short_codes.txt)
--   ZIPF_EXPONENT    : Zipf skew exponent s > 0 (default: 1.2)

local counter = 1
local threads = {}

local codes = {}
local code_count = 0
local cdf = {}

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

local function build_zipf_cdf(n, exponent)
  local table_cdf = {}
  local harmonic = 0.0
  for i = 1, n do
    harmonic = harmonic + (1.0 / (i ^ exponent))
    table_cdf[i] = harmonic
  end
  for i = 1, n do
    table_cdf[i] = table_cdf[i] / harmonic
  end
  table_cdf[n] = 1.0
  return table_cdf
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
  code_count = #codes

  local parsed_exp = tonumber(os.getenv("ZIPF_EXPONENT")) or 1.2
  if parsed_exp <= 0 then
    parsed_exp = 1.2
  end
  cdf = build_zipf_cdf(code_count, parsed_exp)

  math.randomseed(os.time() + (id or 1) * 100003)
  math.random()
  math.random()
  math.random()

  wrk.headers["User-Agent"] = "CampaignLink-Bench-Zipf/1.0"
  wrk.headers["Referer"] = "https://bench.example.com/zipf"

  status_302 = 0
  status_404 = 0
  status_410 = 0
  status_503 = 0
  status_5xx = 0
  status_other = 0
  total_responses = 0
end

function request()
  local u = math.random()
  local lo = 1
  local hi = code_count
  while lo < hi do
    local mid = math.floor((lo + hi) / 2)
    if u <= cdf[mid] then
      hi = mid
    else
      lo = mid + 1
    end
  end
  return wrk.format("GET", "/r/" .. codes[lo])
end

function response(status, headers, body)
  total_responses = total_responses + 1
  if status == 302 then
    status_302 = status_302 + 1
  elseif status == 404 then
    status_404 = status_404 + 1
  elseif status == 410 then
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
  local sum_302 = 0
  local sum_404 = 0
  local sum_410 = 0
  local sum_503 = 0
  local sum_5xx = 0
  local sum_other = 0
  local sum_total = 0

  for _, thread in ipairs(threads) do
    sum_302 = sum_302 + (thread:get("status_302") or 0)
    sum_404 = sum_404 + (thread:get("status_404") or 0)
    sum_410 = sum_410 + (thread:get("status_410") or 0)
    sum_503 = sum_503 + (thread:get("status_503") or 0)
    sum_5xx = sum_5xx + (thread:get("status_5xx") or 0)
    sum_other = sum_other + (thread:get("status_other") or 0)
    sum_total = sum_total + (thread:get("total_responses") or 0)
  end

  print("--- BENCH_STATUS_COUNTS ---")
  print("SCENARIO=zipf")
  print("STATUS_302=" .. tostring(sum_302))
  print("STATUS_404=" .. tostring(sum_404))
  print("STATUS_410=" .. tostring(sum_410))
  print("STATUS_503=" .. tostring(sum_503))
  print("STATUS_5XX=" .. tostring(sum_5xx))
  print("STATUS_OTHER=" .. tostring(sum_other))
  print("TOTAL_RESPONSES=" .. tostring(sum_total))
  print("--- END_BENCH_STATUS_COUNTS ---")
end
