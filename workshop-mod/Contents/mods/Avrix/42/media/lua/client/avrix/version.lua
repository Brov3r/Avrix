-- Shows the installed Workshop mod version, not the Java loader version.
--
-- A cache marker cannot identify the current JVM or its loader build.

local UI = require "avrix/ui"

require "ISUI/ISVersionWaterMark"
require "OptionScreens/MainScreen"

--- Original main menu constructor kept for the version tag wrapper.
local MainScreenOriginalNew = MainScreen.new
--- Original watermark constructor kept for the version tag wrapper.
local WaterMarkUIOriginalNew = WaterMarkUI.new

--- Cached Avrix mod version, or false when it could not be read.
local avrixVersion = nil

--- Writes a warning Avrix line.
---@param message string Message to write.
local function logWarn(message)
    print("WARN: [Avrix] " .. tostring(message))
end

--- Reads the Avrix mod version used in the version tag.
---@return string|nil version Mod version, or nil when it is unavailable.
local function readAvrixVersion()
    if avrixVersion ~= nil then
        return avrixVersion or nil
    end

    local version = nil
    if type(getModInfoByID) == "function" then
        local ok, value = pcall(function()
            local modInfo = getModInfoByID("Avrix")
            return modInfo and modInfo:getModVersion() or nil
        end)
        if ok then
            version = value
        end
    end

    if version == nil or version == "" then
        avrixVersion = false
        logWarn("failed to read the Avrix mod version for the version label")
        return nil
    end

    avrixVersion = version
    return version
end

--- Builds the suffix appended to the game version text.
---@return string suffix Workshop mod version label, or an empty string when unavailable.
local function buildSuffix()
    local version = readAvrixVersion()
    if version == nil then
        return ""
    end

    return " (" .. UI.translate("UI_Avrix_ModVersionLabel", "Avrix mod") .. " v" .. tostring(version) .. ")"
end

--- Appends the Avrix version tag to the main menu version text.
---@param inGame boolean Whether the screen is the in-game escape menu.
---@return MainScreen screen New main menu screen.
function MainScreen:new(inGame)
    local screen = MainScreenOriginalNew(self, inGame)
    screen.version = screen.version .. buildSuffix()
    return screen
end

--- Appends the Avrix version tag to the in-game version watermark.
---@param x number Screen X position of the watermark.
---@param y number Screen Y position of the watermark.
---@param width number Watermark width in pixels.
---@param height number Watermark height in pixels.
---@return WaterMarkUI panel New watermark panel.
function WaterMarkUI:new(x, y, width, height)
    local panel = WaterMarkUIOriginalNew(self, x, y, width, height)
    panel.version = panel.version .. buildSuffix()
    return panel
end
