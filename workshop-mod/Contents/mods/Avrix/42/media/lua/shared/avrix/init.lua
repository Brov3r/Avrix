-- Avrix runtime check.
--
-- Cache observations cannot identify the JVM executing Lua.

local Runtime = require "avrix/runtime"

--- Writes an informational Avrix line.
---@param message string Message to write.
local function logInfo(message)
    print("INFO: [Avrix] " .. tostring(message))
end

--- Writes a warning Avrix line.
---@param message string Message to write.
local function logWarn(message)
    print("WARN: [Avrix] " .. tostring(message))
end

local observation = Runtime.inspect()
if observation.state == "single-owner" or observation.state == "conflict" then
    if observation.state == "single-owner" then
        logInfo("One live Avrix owner signal is present in this cache.")
    else
        logInfo("Multiple live Avrix owners share this cache; no single owner can be selected.")
    end
    for _, owner in ipairs(observation.owners) do
        logInfo("Cache owner " .. owner.id .. " (PID " .. owner.pid .. "); not identified as this JVM.")
    end
elseif observation.state == "legacy" then
    logInfo("A live legacy Avrix cache signal is present; its owner cannot be identified.")
elseif observation.state == "not-detected" then
    logWarn("No Avrix runtime marker was detected in this cache; this is not proof of the JVM launch mode.")
    logWarn("If Java plugins were expected, check the Avrix launch profile and loader logs.")
else
    logInfo("Avrix cache diagnostics are unavailable or changing; no conclusion about this JVM's loader is possible.")
end
