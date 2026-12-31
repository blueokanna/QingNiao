#!/usr/bin/env pwsh
# Non-interactive device checks for Qingniao SMS.
#
# Verifies the installed SMS handlers, default role, runtime permissions,
# stopped state, radio service and notifications. Use -ProbeDebugReceiver only
# for debug builds when starting the app process is acceptable. Real inbound SMS still
# needs another phone; the script prints the remaining manual step.
#
# Usage:
#   powershell -NoProfile -ExecutionPolicy Bypass -File tool\verify-device.ps1
#   powershell ... -Serial emulator-5554

[CmdletBinding()]
param(
    [string]$Serial = "",
    [string]$Package = "com.blue.qingniao",
    [switch]$ProbeDebugReceiver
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

function Test-QingniaoHandler([string]$Query, [string]$Action, [string[]]$IntentOptions = @()) {
    # PackageManager queries do not launch the UI or send a message. A package
    # filter tests eligibility independently of which SMS app the user chose.
    $arguments = @('shell', 'cmd', 'package', $Query, '--components', '--user', $userId,
                   '-a', $Action, '-p', $Package) + $IntentOptions
    $handlers = @(Invoke-Adb $arguments)
    $description = "$Action $($IntentOptions -join ' ')".Trim()
    if ($LASTEXITCODE -ne 0 -or ($handlers -match 'Unknown command|Unknown option|SecurityException')) {
        Write-Result 'WARN' "system could not inspect $description"
    } elseif ($handlers -match "^\s*$([regex]::Escape($Package))/\S+") {
        Write-Result 'PASS' "registered $description"
    } else {
        Write-Result 'FAIL' "no enabled handler for $description"
    }
}

if ($Package -notmatch '^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$') {
    Write-Result 'FAIL' 'invalid Android application ID'
    exit 1
}
$devices = @(& adb devices | ForEach-Object { if ($_ -match '^(\S+)\s+device\s*$') { $Matches[1] } })
if (-not $devices) {
    Write-Result "FAIL" "no adb device connected"
    exit 1
}
if (-not $Serial) {
    if ($devices.Count -gt 1) {
        Write-Result "FAIL" "more than one device is connected. Specify -Serial."
        exit 1
    }
    $Serial = $devices[0]
} elseif ($Serial -cnotin $devices) {
    Write-Result "FAIL" "device $Serial is not connected or authorized"
    exit 1
}
Write-Result "PASS" "device $Serial"

$model = (Invoke-Adb @("shell", "getprop", "ro.product.model") | Out-String).Trim()
$sdk = (Invoke-Adb @("shell", "getprop", "ro.build.version.sdk") | Out-String).Trim()
$rom = (Invoke-Adb @("shell", "getprop", "ro.build.version.release") | Out-String).Trim()
Write-Host "      model=$model android=$rom api=$sdk" -ForegroundColor DarkGray

$userId = (Invoke-Adb @("shell", "am", "get-current-user") | Out-String).Trim()
if ($userId -notmatch '^\d+$') {
    Write-Result "FAIL" "could not determine the current Android user"
    exit 1
}
$path = (Invoke-Adb @("shell", "pm", "path", "--user", $userId, $Package) | Out-String).Trim()
if ($path -match "package:") {
    Write-Result "PASS" "$Package installed"
} else {
    Write-Result "FAIL" "$Package not installed"
    exit 1
}

$holders = @(Invoke-Adb @("shell", "cmd", "role", "get-role-holders", "--user", $userId, "android.app.role.SMS") |
    ForEach-Object { ([string]$_).Trim() } | Where-Object { $_ })
if ($LASTEXITCODE -ne 0) {
    Write-Result "WARN" "unable to inspect the SMS role for Android user $userId"
} elseif ($Package -in $holders) {
    Write-Result "PASS" "default SMS role held"
} else {
    Write-Result "FAIL" "default SMS role NOT held (holders: $($holders -join ', '))"
}

Test-QingniaoHandler 'query-receivers' 'android.provider.Telephony.SMS_DELIVER'
Test-QingniaoHandler 'query-receivers' 'android.provider.Telephony.SMS_RECEIVED'
Test-QingniaoHandler 'query-receivers' 'android.provider.Telephony.WAP_PUSH_DELIVER' @('-t', 'application/vnd.wap.mms-message')
Test-QingniaoHandler 'query-activities' 'android.intent.action.MAIN' @('-c', 'android.intent.category.APP_MESSAGING')
foreach ($scheme in 'sms:', 'smsto:', 'mms:', 'mmsto:') {
    Test-QingniaoHandler 'query-activities' 'android.intent.action.SENDTO' @('-c', 'android.intent.category.DEFAULT', '-d', $scheme)
    Test-QingniaoHandler 'query-services' 'android.intent.action.RESPOND_VIA_MESSAGE' @('-c', 'android.intent.category.DEFAULT', '-d', $scheme)
}

$dump = (Invoke-Adb @("shell", "dumpsys", "package", $Package) | Out-String)
$userDump = [regex]::Match($dump, "(?ms)^\s*User $([regex]::Escape($userId)):\s*.*?(?=^\s*User \d+:|\z)").Value
$requiredPermissions = @("READ_SMS", "SEND_SMS", "RECEIVE_SMS", "RECEIVE_MMS", "RECEIVE_WAP_PUSH")
if ([int]$sdk -ge 33) { $requiredPermissions += "POST_NOTIFICATIONS" }
foreach ($permission in $requiredPermissions) {
    if ($userDump -match "android\.permission\.$permission\s*:\s*granted=true") {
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
    Write-Result "FAIL" "Android reports stopped=true. Open Qingniao once and allow background activity and auto-start in system settings."
} elseif ($userFlags -match '\bstopped=false\b') {
    Write-Result "PASS" "Android has not marked the app as stopped"
} else {
    Write-Result "WARN" "unable to inspect the stopped state for Android user $userId"
}

$running = (Invoke-Adb @("shell", "pidof", $Package) | Out-String).Trim()
if (-not $running) {
    Write-Host "      no app process is running" -ForegroundColor DarkGray
} else {
    Write-Host "      app process already running" -ForegroundColor DarkGray
}

# An accepted recovery job can remain ineligible even with stopped=false.
$bucket = (Invoke-Adb @("shell", "am", "get-standby-bucket", "--user", $userId, $Package) | Out-String).Trim()
if ($bucket -in @('45', '50')) {
    $bucketName = if ($bucket -eq '50') { 'NEVER' } else { 'RESTRICTED' }
    Write-Result "WARN" "standby bucket $bucketName can delay pending inbox retries. Check background settings."
} elseif ($bucket -match '^\d+$') {
    Write-Host "      app standby bucket=$bucket" -ForegroundColor DarkGray
}

$airplane = (Invoke-Adb @("shell", "settings", "get", "global", "airplane_mode_on") | Out-String).Trim()
if ($airplane -eq "1") {
    Write-Result "WARN" "airplane mode is ON - real SMS/MMS cannot be tested"
} else {
    $telephony = (Invoke-Adb @("shell", "dumpsys", "telephony.registry") | Out-String)
    # Count only live per-phone service state. The event history repeats these fields.
    $inService = ([regex]::Matches($telephony, '(?m)^\s*mServiceState=[^\r\n]*\bmVoiceRegState=0\(IN_SERVICE\)')).Count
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
    # Inspect notification details only in the explicitly requested debug probe.
    if ($ProbeDebugReceiver -and [int]$sdk -ge 36) {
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
    Write-Host "      no active Qingniao notifications" -ForegroundColor DarkGray
}

if ($ProbeDebugReceiver) {
    $logStart = (Invoke-Adb @("shell", "date", "+%s.000") | Out-String).Trim()
    Invoke-Adb @("shell", "am", "broadcast", "--user", $userId, "-n", "$Package/com.blue.qingniao.DebugNotifyReceiver", "-a", "com.blue.qingniao.DEBUG_ACCESS") | Out-Null
    Start-Sleep -Seconds 2
    $debugLog = (Invoke-Adb @("logcat", "-d", "-T", $logStart, "-s", "QingniaoDebug") | Out-String)
    if ($debugLog -match "access=\{(.*)\}") {
        Write-Result "PASS" "debug self-check: $($Matches[1])"
    } else {
        Write-Result "WARN" "debug receiver unavailable (release build or disabled)"
    }
}

Write-Host ""
Write-Host "Remaining manual step (real inbound wake):" -ForegroundColor Cyan
Write-Host "  1. turn off airplane mode, keep cellular on"
Write-Host "  2. go Home, run 'adb -s $Serial shell am kill --user $userId $Package', then verify 'adb -s $Serial shell pidof $Package' is empty"
Write-Host "  3. send one SMS from another phone and check for its notification before opening Qingniao"
Write-Host "  4. open Qingniao and verify that the inbox contains one copy"
Write-Host ""
Write-Host ("Summary: PASS={0} WARN={1} FAIL={2}" -f $script:pass, $script:warn, $script:fail)
if ($script:fail -gt 0) { exit 1 } else { exit 0 }
