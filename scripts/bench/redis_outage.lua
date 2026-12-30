-- wrk Lua script: Redis outage fault drill mixed traffic (hot warmed set + cold tail + missing keys).
-- Environment variables:
--   SHORT_CODES_FILE : path to newline-delimited short codes file (fallback: CODES_FILE, default: short_codes.txt)
--   HOT_COUNT        : number of leading hot short codes pre-warmed into L1 (default: 50, capped by total codes)
--   HOT_RATIO        : percentage [0..100] of traffic targeting the warmed hot set (default: 80)
--   MISS_RATIO       : percentage [0..100] of traffic targeting nonexistent synthetic codes (default: 5)
--                      Remaining (100 - HOT_RATIO - MISS_RATIO)% targets cold tail valid links (default: 15).

local counter = 1
local threads = {}

local codes = {}
local code_count = 0
local hot_count = 50
local hot_ratio = 80
local cold_valid_cutoff = 95
local alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
local alphabet_len = #alphabet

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

local function generate_miss_code()
  -- Real short codes are strictly 8-char Base62; 12-char "zzMiss" + 6 random chars never collides.
  local c1 = math.random(1, alphabet_len)
  local c2 = math.random(1, alphabet_len)
  local c3 = math.random(1, alphabet_len)
  local c4 = math.random(1, alphabet_len)
  local c5 = math.random(1, alphabet_len)
  local c6 = math.random(1, alphabet_len)
  return "zzMiss"
    .. alphabet:sub(c1, c1)
    .. alphabet:sub(c2, c2)
    .. alphabet:sub(c3, c3)
    .. alphabet:sub(c4, c4)
    .. alphabet:sub(c5, c5)
    .. alphabet:sub(c6, c6)
end

local function parse_ratio(env_name, default_value, min_value, max_value)
  local raw = os.getenv(env_name)
  local parsed = tonumber(raw)
  if parsed == nil then
    parsed = default_value
  else
    parsed = math.floor(parsed)
  end
  if parsed < min_value then
    parsed = min_value
  end
  if parsed > max_value then
    parsed = max_value
  end
  return parsed
end

function setup(thread)
  thread:set("id", counter)
  threads[counter] = thread
  counter = counter + 1
end

function init(args)
  local codes_file = os.getenv("SHORT_CODES_FILE")
  if not codes_file or #codes_file == 0 then
    codes_file = os.getenv("CODES_FILE")
  end
  if not codes_file or #codes_file == 0 then
    codes_file = "short_codes.txt"
  end

  codes = load_codes(codes_file)
  code_count = #codes

  local parsed_hot = tonumber(os.getenv("HOT_COUNT")) or 50
  parsed_hot = math.floor(parsed_hot)
  if parsed_hot < 1 then
    parsed_hot = 1
  end
  if parsed_hot > code_count then
    parsed_hot = code_count
  end
  hot_count = parsed_hot

  hot_ratio = parse_ratio("HOT_RATIO", 80, 0, 100)
  local max_miss = 100 - hot_ratio
  local default_miss = 5
  if default_miss > max_miss then
    default_miss = max_miss
  end
  local miss_ratio = parse_ratio("MISS_RATIO", default_miss, 0, max_miss)
  cold_valid_cutoff = 100 - miss_ratio

  math.randomseed(os.time() + (id or 1) * 100003)
  math.random()
  math.random()
  math.random()

  wrk.headers["User-Agent"] = "CampaignLink-Bench-RedisOutage/1.0"
  wrk.headers["Referer"] = "https://bench.example.com/redis-outage"

  status_302 = 0
  status_404 = 0
  status_410 = 0
  status_503 = 0
  status_5xx = 0
  status_other = 0
  total_responses = 0

  req_queue = {}
  req_head = 1
  req_tail = 0
  valid_sent = 0
  missing_sent = 0
  saw_body_class = 0
  fifo_valid_302 = 0
  fifo_missing_302 = 0
  valid_404 = 0
  valid_503 = 0
  missing_404 = 0
  missing_503 = 0
end

function request()
  local roll = math.random(1, 100)
  local code
  local req_class
  if roll <= hot_ratio then
    code = codes[math.random(1, hot_count)]
    req_class = "valid"
  elseif roll <= cold_valid_cutoff then
    if code_count > hot_count then
      code = codes[math.random(hot_count + 1, code_count)]
    else
      code = codes[math.random(1, code_count)]
    end
    req_class = "valid"
  else
    code = generate_miss_code()
    req_class = "missing"
  end

  if req_class == "missing" then
    missing_sent = missing_sent + 1
  else
    valid_sent = valid_sent + 1
  end
  req_tail = req_tail + 1
  req_queue[req_tail] = req_class

  return wrk.format("GET", "/r/" .. code)
end

function response(status, headers, body)
  total_responses = total_responses + 1

  local fifo_class = nil
  if req_head <= req_tail then
    fifo_class = req_queue[req_head]
    req_queue[req_head] = nil
    req_head = req_head + 1
  end

  local body_class = nil
  if type(body) == "string" and #body > 0 then
    if body:find("/r/zzMiss", 1, true) or body:find("zzMiss", 1, true) then
      body_class = "missing"
    elseif body:find("/r/", 1, true) or body:find("TRACKING_LINK_NOT_FOUND", 1, true) then
      body_class = "valid"
    end
  end

  if body_class ~= nil then
    saw_body_class = 1
  end

  local effective_class = body_class or fifo_class or "valid"

  if status == 302 then
    status_302 = status_302 + 1
    if (fifo_class or "valid") == "missing" then
      fifo_missing_302 = fifo_missing_302 + 1
    else
      fifo_valid_302 = fifo_valid_302 + 1
    end
  elseif status == 404 then
    status_404 = status_404 + 1
    if effective_class == "missing" then
      missing_404 = missing_404 + 1
    else
      valid_404 = valid_404 + 1
    end
  elseif status == 410 then
    status_410 = status_410 + 1
  elseif status == 503 then
    status_503 = status_503 + 1
    if effective_class == "missing" then
      missing_503 = missing_503 + 1
    else
      valid_503 = valid_503 + 1
    end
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
  local sum_valid_302 = 0
  local sum_valid_404 = 0
  local sum_valid_503 = 0
  local sum_missing_404 = 0
  local sum_missing_302 = 0
  local sum_missing_503 = 0

  for _, thread in ipairs(threads) do
    local t_302 = thread:get("status_302") or 0
    local t_valid_404 = thread:get("valid_404") or 0
    local t_valid_503 = thread:get("valid_503") or 0
    local t_missing_404 = thread:get("missing_404") or 0
    local t_missing_503 = thread:get("missing_503") or 0
    local t_valid_302
    local t_missing_302

    if (thread:get("saw_body_class") or 0) == 1 then
      local t_valid_sent = thread:get("valid_sent") or 0
      local max_valid_302 = t_valid_sent - t_valid_404 - t_valid_503
      if max_valid_302 < 0 then
        max_valid_302 = 0
      end
      if t_302 > max_valid_302 then
        t_valid_302 = max_valid_302
        t_missing_302 = t_302 - max_valid_302
      else
        t_valid_302 = t_302
        t_missing_302 = 0
      end
    else
      t_valid_302 = thread:get("fifo_valid_302") or 0
      t_missing_302 = thread:get("fifo_missing_302") or 0
    end

    sum_302 = sum_302 + t_302
    sum_404 = sum_404 + (thread:get("status_404") or 0)
    sum_410 = sum_410 + (thread:get("status_410") or 0)
    sum_503 = sum_503 + (thread:get("status_503") or 0)
    sum_5xx = sum_5xx + (thread:get("status_5xx") or 0)
    sum_other = sum_other + (thread:get("status_other") or 0)
    sum_total = sum_total + (thread:get("total_responses") or 0)
    sum_valid_302 = sum_valid_302 + t_valid_302
    sum_valid_404 = sum_valid_404 + t_valid_404
    sum_valid_503 = sum_valid_503 + t_valid_503
    sum_missing_404 = sum_missing_404 + t_missing_404
    sum_missing_302 = sum_missing_302 + t_missing_302
    sum_missing_503 = sum_missing_503 + t_missing_503
  end

  local sock_errors = 0
  if summary and summary.errors then
    sock_errors = (summary.errors.connect or 0)
      + (summary.errors.read or 0)
      + (summary.errors.write or 0)
      + (summary.errors.timeout or 0)
  end

  print("--- BENCH_STATUS_COUNTS ---")
  print("SCENARIO=redis-outage")
  print("STATUS_302=" .. tostring(sum_302))
  print("STATUS_404=" .. tostring(sum_404))
  print("STATUS_410=" .. tostring(sum_410))
  print("STATUS_503=" .. tostring(sum_503))
  print("STATUS_5XX=" .. tostring(sum_5xx))
  print("STATUS_OTHER=" .. tostring(sum_other))
  print("VALID_302=" .. tostring(sum_valid_302))
  print("VALID_404=" .. tostring(sum_valid_404))
  print("VALID_503=" .. tostring(sum_valid_503))
  print("MISSING_404=" .. tostring(sum_missing_404))
  print("MISSING_302=" .. tostring(sum_missing_302))
  print("MISSING_503=" .. tostring(sum_missing_503))
  print("SOCKET_ERRORS=" .. tostring(sock_errors))
  print("TOTAL_RESPONSES=" .. tostring(sum_total))
  print("--- END_BENCH_STATUS_COUNTS ---")
end
