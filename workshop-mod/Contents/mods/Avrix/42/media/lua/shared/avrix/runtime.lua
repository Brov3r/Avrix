-- Cache diagnostics, not proof that the current JVM was started through Avrix.
-- PZ 42.22.2 exports getFileReader, cacheFileExists, getTimestampMs and isSystemWindows.
-- No current-JVM identity channel is assumed. The legacy isActive helper reports
-- live cache signals; inspect distinguishes one observed owner from conflicting owners.

--- Maximum heartbeat age accepted as a cache observation.
local MAX_MARKER_AGE_MS = 5 * 60 * 1000

local REGISTRY_NAME = "avrix-sessions.index"
local REGISTRY_HEADER = "AVRIX-RUNTIME-1"
local LEGACY_MARKER_NAME = "avrix-active.marker"
local MAX_OWNERS = 256

--- Runtime state helper for the Avrix loader marker.
---@class AvrixRuntime
local AvrixRuntime = {}

--- Reads a bounded snapshot and always closes its reader.
---@param name string Cache-relative file name.
---@param maxLines number Maximum accepted line count.
---@return table|nil lines Complete lines, or nil on absence or error.
---@return string|nil error Missing or unavailable status when no snapshot is returned.
local function readLines(name, maxLines)
    if type(getFileReader) ~= "function" then
        return nil, "unavailable"
    end
    local opened, reader = pcall(getFileReader, name, false)
    if not opened then
        return nil, "unavailable"
    end
    if reader == nil then
        return nil, "missing"
    end

    local lines = {}
    local ok, complete = pcall(function()
        for index = 1, maxLines + 1 do
            local line = reader:readLine()
            if line == nil then
                return true
            end
            lines[index] = line
        end
        return false
    end)
    pcall(function()
        reader:close()
    end)
    if not ok or not complete then
        return nil, "unavailable"
    end
    return lines, nil
end

--- Checks presence without interpreting a foreign marker as current-session proof.
---@param name string Cache-relative file name.
---@return boolean|nil present Presence, or nil when the check is unavailable.
local function markerExists(name)
    if type(cacheFileExists) ~= "function" then
        return nil
    end
    local ok, exists = pcall(cacheFileExists, name)
    if not ok or type(exists) ~= "boolean" then
        return nil
    end
    return exists
end

--- Reads wall-clock time without assuming that every Lua environment exposes it.
---@return number|nil now Milliseconds since the epoch, or nil when unavailable.
local function currentTime()
    if type(getTimestampMs) == "function" then
        local ok, value = pcall(getTimestampMs)
        if ok and type(value) == "number" then
            return value
        end
    end
    if os and type(os.time) == "function" then
        local ok, value = pcall(os.time)
        if ok and type(value) == "number" then
            return value * 1000
        end
    end
    return nil
end

--- Parses the versioned registry without accepting partial or duplicate records.
---@param lines table Snapshot returned by readLines.
---@return table|nil entries Owner records, or nil for an invalid registry.
local function parseRegistry(lines)
    if #lines < 2 or lines[1] ~= REGISTRY_HEADER or lines[#lines] ~= "END" then
        return nil
    end
    local entries = {}
    local seen = {}
    for index = 2, #lines - 1 do
        local id, pid, started, mode, legacy =
            lines[index]:match("^([0-9a-f%-]+)|([1-9][0-9]*)|([0-9]+)|([WH])|([LN])$")
        if not id or #id ~= 36 or seen[id] then
            return nil
        end
        seen[id] = true
        entries[#entries + 1] = {id = id, pid = pid, started = started, mode = mode, legacy = legacy}
    end
    return entries
end

--- Checks a liveness signal without determining its relationship to this JVM.
---@param name string Cache-relative marker name.
---@param mode string Windows presence or timestamp-heartbeat mode.
---@return boolean|nil observed True for an observed signal, false for absence, nil for uncertain reads.
local function signalObserved(name, mode)
    if mode == "W" then
        return markerExists(name)
    end
    local lines, failure = readLines(name, 1)
    if not lines then
        if failure == "missing" and markerExists(name) == false then
            return false
        end
        return nil
    end
    if #lines ~= 1 or #lines[1] ~= 20 or not lines[1]:match("^%d+$") then
        return nil
    end
    local now = currentTime()
    local timestamp = tonumber(lines[1])
    if not now or not timestamp or now < timestamp then
        return nil
    end
    return now - timestamp <= MAX_MARKER_AGE_MS
end

--- Resolves legacy marker mode using exported platform helpers.
---@return string|nil mode Windows presence or timestamp-heartbeat mode, or nil when unknown.
local function legacyMode()
    if type(isSystemWindows) == "function" then
        local ok, windows = pcall(isSystemWindows)
        if ok and type(windows) == "boolean" then
            return windows and "W" or "H"
        end
    end
    if type(getFileSeparator) == "function" then
        local ok, separator = pcall(getFileSeparator)
        if ok and (separator == "\\" or separator == "/") then
            return separator == "\\" and "W" or "H"
        end
    end
    return nil
end

--- Describes a legacy-only signal honestly when the owner registry is absent or empty.
---@return table observation Diagnostic state with no inferred current-session identity.
local function legacyObservation()
    local mode = legacyMode()
    if mode == nil then
        return {state = "unavailable", owners = {}}
    end
    local observed = signalObserved(LEGACY_MARKER_NAME, mode)
    if observed == true then
        return {state = "legacy", owners = {}, legacy = true}
    end
    if observed == false then
        return {state = "not-detected", owners = {}}
    end
    return {state = "unavailable", owners = {}}
end

--- Observes cache owners using complete, matching registry snapshots.
---@return table observation Single-owner, conflict, legacy, not-detected or unavailable cache state.
function AvrixRuntime.inspect()
    for attempt = 1, 2 do
        local lines, failure = readLines(REGISTRY_NAME, MAX_OWNERS + 2)
        if not lines then
            if failure == "missing" and markerExists(REGISTRY_NAME) == false then
                return legacyObservation()
            end
            return {state = "unavailable", owners = {}}
        end
        local entries = parseRegistry(lines)
        if not entries then
            return {state = "unavailable", owners = {}}
        end
        local owners = {}
        local uncertain = false
        for _, owner in ipairs(entries) do
            local observed = signalObserved("avrix-session-" .. owner.id .. ".marker", owner.mode)
            if observed == nil then
                uncertain = true
            elseif observed then
                owners[#owners + 1] = owner
            end
        end
        local after = readLines(REGISTRY_NAME, MAX_OWNERS + 2)
        if after and table.concat(lines, "\n") == table.concat(after, "\n") then
            if uncertain then
                return {state = "unavailable", owners = owners}
            end
            if #owners == 1 then
                return {state = "single-owner", owners = owners}
            end
            if #owners > 1 then
                return {state = "conflict", owners = owners}
            end
            return legacyObservation()
        end
    end
    return {state = "unavailable", owners = {}}
end

--- Reports a live cache signal, preserving the legacy helper's non-process-specific meaning.
--- A true result never proves that the JVM running Lua is an Avrix owner.
---@return boolean active True when an observed owner or a live legacy cache marker is available.
function AvrixRuntime.isActive()
    local observation = AvrixRuntime.inspect()
    if #observation.owners > 0 or observation.legacy == true then
        return true
    end
    -- Older Java loaders and unavailable registries may still provide the original cache signal.
    return legacyObservation().legacy == true
end

return AvrixRuntime
