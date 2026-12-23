#!/usr/bin/env pwsh
# Non-interactive device checks for Qingniao SMS (debug build).
#
# Verifies: adb device, package installed, default SMS role, runtime permissions,
# radio/airplane state, notification permission, and (debug builds) the promoted
# notification capability via the DEBUG_ACCESS broadcast. Real inbound SMS still
# needs another phone; the script prints the remaining manual step.
#
# Usage:
#   powershell -NoProfile -ExecutionPolicy Bypass -File tool\verify-device.ps1
#   powershell ... -Serial 3B164H019D900000

[CmdletBinding()]
param(
    [string]$Serial = "",
    [string]$Package = "com.blue.qingniao"
)

$ErrorActionPreference = "Continue"
$script:pass = 0
$script:warn = 0
$script:fail = 0

function Write-Result([string]$state, [string]$message) {
    switch ($state) {
        "PASS" { $script:pass++; Write-Host "PASS  $message" -ForegroundColor Green }
        "WARN" { $script:warn++; Write-Host "WARN  $message" -ForegroundColor Yellow }
        default { $script:fail++; Write-Host "FAIL  $message" -ForegroundColor Red }
    }
}

function Invoke-Adb([string[]]$Arguments) {
    if ($Serial) { & adb -s $Serial @Arguments 2>&1 } else { & adb @Arguments 2>&1 }
}

$devices = (& adb devices 2>&1) | Select-String "device$"
if (-not $devices) {
    Write-Result "FAIL" "no adb device connected"
    exit 1
}
if (-not $Serial) {
    $Serial = (($devices[0] -split "\s+")[0])
}
Write-Result "PASS" "device $Serial"

$model = (Invoke-Adb @("shell", "getprop", "ro.product.model") | Out-String).Trim()
$sdk = (Invoke-Adb @("shell", "getprop", "ro.build.version.sdk") | Out-String).Trim()
$rom = (Invoke-Adb @("shell", "getprop", "ro.build.version.release") | Out-String).Trim()
Write-Host "      model=$model android=$rom api=$sdk" -ForegroundColor DarkGray

$path = (Invoke-Adb @("shell", "pm", "path", $Package) | Out-String).Trim()
if ($path -match "package:") {
    Write-Result "PASS" "$Package installed"
} else {
    Write-Result "FAIL" "$Package not installed"
    exit 1
}

$userId = (Invoke-Adb @("shell", "am", "get-current-user") | Out-String).Trim()
$holders = @(Invoke-Adb @("shell", "cmd", "role", "get-role-holders", "--user", $userId, "android.app.role.SMS") |
    ForEach-Object { ([string]$_).Trim() } | Where-Object { $_ })
if ($LASTEXITCODE -ne 0) {
    Write-Result "WARN" "unable to inspect the SMS role for Android user $userId"
} elseif ($Package -in $holders) {
    Write-Result "PASS" "default SMS role held"
} else {
    Write-Result "FAIL" "default SMS role NOT held (holders: $($holders -join ', '))"
}

$dump = (Invoke-Adb @("shell", "dumpsys", "package", $Package) | Out-String)
$requiredPermissions = @("READ_SMS", "SEND_SMS", "RECEIVE_SMS", "RECEIVE_MMS")
if ([int]$sdk -ge 33) { $requiredPermissions += "POST_NOTIFICATIONS" }
foreach ($permission in $requiredPermissions) {
    if ($dump -match "$permission\s*:\s*granted=true") {
        Write-Result "PASS" "permission $permission"
    } else {
        Write-Result "FAIL" "permission $permission not granted"
    }
}
if ($dump -match "POST_PROMOTED_NOTIFICATIONS") {
    Write-Result "PASS" "declares POST_PROMOTED_NOTIFICATIONS"
} else {
    Write-Result "WARN" "POST_PROMOTED_NOTIFICATIONS not declared (no fluid cloud)"
}

$userFlags = [regex]::Match($dump, "(?m)^\s*User $([regex]::Escape($userId)):\s*([^\r\n]+)").Groups[1].Value
if ($userFlags -match '\bstopped=true\b') {
    Write-Result "WARN" "Android has stopped this package; open Qingniao before testing background delivery"
}

$airplane = (Invoke-Adb @("shell", "settings", "get", "global", "airplane_mode_on") | Out-String).Trim()
if ($airplane -eq "1") {
    Write-Result "WARN" "airplane mode is ON - real SMS/MMS cannot be tested"
} else {
    $telephony = (Invoke-Adb @("shell", "dumpsys", "telephony.registry") | Out-String)
    $inService = ([regex]::Matches($telephony, "mVoiceRegState=0\(IN_SERVICE\)")).Count
    if ($inService -gt 0) {
        Write-Result "PASS" "$inService SIM(s) in service"
    } else {
        Write-Result "WARN" "no SIM reports IN_SERVICE"
    }
}

$notifications = @(Invoke-Adb @("shell", "cmd", "notification", "list") |
    Where-Object { $_ -match "^$([regex]::Escape($userId))\|$([regex]::Escape($Package))\|" })
if ($notifications.Count) {
    Write-Result "PASS" "$($notifications.Count) active Qingniao notification(s)"
    if ([int]$sdk -ge 36) {
        $promoted = $notifications | Where-Object { $_ -match '^[\w.|:-]+$' } | Where-Object {
            $key = $_.Trim()
            (Invoke-Adb @("shell", "cmd notification get '$key'") | Out-String) -match '\bPROMOTED_ONGOING\b'
        } | Select-Object -First 1
        if ($promoted) {
            Write-Result "PASS" "promoted (fluid cloud) notification present"
        } else {
            Write-Result "WARN" "no promoted Qingniao notification active"
        }
    }
} else {
    Write-Result "WARN" "no active Qingniao notifications"
}

$logStart = (Invoke-Adb @("shell", "date", "+%s.000") | Out-String).Trim()
Invoke-Adb @("shell", "am", "broadcast", "-n", "$Package/com.blue.qingniao.DebugNotifyReceiver", "-a", "com.blue.qingniao.DEBUG_ACCESS") | Out-Null
Start-Sleep -Seconds 2
$debugLog = (Invoke-Adb @("logcat", "-d", "-T", $logStart, "-s", "QingniaoDebug") | Out-String)
if ($debugLog -match "access=\{(.*)\}") {
    Write-Result "PASS" "debug self-check: $($Matches[1])"
} elseif ($debugLog -match "QingniaoDebug") {
    Write-Result "WARN" "debug receiver ran but no access line"
} else {
    Write-Result "WARN" "debug receiver unavailable (release build or disabled)"
}

Write-Host ""
Write-Host "Remaining manual step (real inbound wake):" -ForegroundColor Cyan
Write-Host "  1. turn off airplane mode, keep cellular on"
Write-Host "  2. go Home, run 'adb -s $Serial shell am kill $Package', then verify 'adb -s $Serial shell pidof $Package' is empty"
Write-Host "  3. send one SMS from another phone and check for its notification before opening Qingniao"
Write-Host "  4. open Qingniao and verify that the inbox contains one copy"
Write-Host ""
Write-Host ("Summary: PASS={0} WARN={1} FAIL={2}" -f $script:pass, $script:warn, $script:fail)
if ($script:fail -gt 0) { exit 1 } else { exit 0 }
