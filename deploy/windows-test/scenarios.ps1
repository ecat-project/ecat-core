# =====================================================================
# ECAT supervisor Windows 场景测试脚本（配套 deploy/windows-test/README.md）
#
# 用途：半自动执行 README §4 场景 W-a..W-g——识别进程树（服务→nssm→java supervisor
#       →java core）、按已核实 PID 终止、轮询 core-api.log 里的 [supervisor] 预期行、
#       HTTP 探测 API 存活，逐项输出「预期 vs 实测」并追加写 results-<时间戳>.txt。
#
# 兼容：Windows PowerShell 2.0+（无 Get-CimInstance 时回退 Get-WmiObject；
#       HTTP 用 System.Net.HttpWebRequest，401 视为存活；不用 Invoke-RestMethod /
#       ConvertFrom-Json / Get-Content -Tail 等 PS3+ 特性）。PS 5.1 / 7.x 亦可。
# 安全：任何终止动作前打印目标 PID + 完整 CommandLine 并按标记二次核对，核对不过
#       即中止场景；绝不按映像名杀。
# 日志语义：每个场景在触发动作前快照日志文件长度，此后只认「快照之后新写入」的行
#       （按换行字节精确推进偏移，半行留给下轮）——杜绝旧启动行被当成新一轮的假 PASS。
# 用法（管理员 PowerShell）：
#   powershell -ExecutionPolicy Bypass -File .\scenarios.ps1 -Scenario A `
#       -ServiceName ECATCore -ApiBase http://127.0.0.1:9999 `
#       -SupervisorLog C:\ecat\logs\core-api.log `
#       -NssmExe C:\ecat\tools\nssm-2.24\win64\nssm.exe
#   -Scenario A|B|C|D|E|F|G 或 -All（顺序跑 A→E；F/G 需人工配合，单跑）
#   W-b 全自动需 -AdminUser <用户> -AdminPass <密码>（否则提示手工点页面重启）
# =====================================================================
param(
    [string]$ServiceName = "ECATCore",
    [string]$ApiBase = "http://127.0.0.1:9999",
    [string]$SupervisorLog = "",
    [string]$AppLog = "",
    [string]$NssmExe = "",
    [string]$AdminUser = "",
    [string]$AdminPass = "",
    [string]$Scenario = "",
    [switch]$All
)

# ---------------- 全局状态 ----------------
$script:BootTimeoutSec = 240      # 等 BOOT_OK / API 恢复的上限（集成加载 1-3 分钟）
$script:StopTimeoutSec = 150      # 等优雅停机完成的上限（core 预算 100s + 余量）
$script:ResultFile = ""
$script:ScenarioFails = 0
$script:ScenarioId = ""
$script:ScenarioStart = $null
$script:SupLogPath = ""
$script:AppLogPath = ""
$script:ScriptDir = ""
$script:LastApiStatus = ""

try { $script:ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path } catch { $script:ScriptDir = "" }
if ($script:ScriptDir -eq "") { $script:ScriptDir = (Get-Location).Path }

# ---------------- 输出与记录 ----------------
function Out-Log([string]$msg) {
    $line = (Get-Date -Format "HH:mm:ss") + " " + $msg
    Write-Host $line
    if ($script:ResultFile -ne "") {
        Add-Content -Path $script:ResultFile -Value $line -Encoding UTF8 -ErrorAction SilentlyContinue
    }
}

function Record-Check([string]$name, [string]$expect, [string]$actual, [bool]$pass) {
    $verdict = "FAIL"
    if ($pass) { $verdict = "PASS" }
    Out-Log ("  [判定:" + $verdict + "] " + $name)
    Out-Log ("    预期: " + $expect)
    Out-Log ("    实测: " + $actual)
    if (-not $pass) { $script:ScenarioFails = $script:ScenarioFails + 1 }
}

function Record-Note([string]$text) {
    Out-Log ("  [记录] " + $text)
}

function Start-Scenario([string]$id, [string]$title) {
    $script:ScenarioFails = 0
    $script:ScenarioId = $id
    $script:ScenarioStart = Get-Date
    Out-Log ""
    Out-Log ("==== [" + $id + "] " + $title + " · 开始 ====")
}

function Finish-Scenario {
    $ts = (Get-Date) - $script:ScenarioStart
    $elapsed = [int]$ts.TotalSeconds
    $verdict = "PASS"
    if ($script:ScenarioFails -gt 0) { $verdict = "FAIL" }
    Out-Log ("==== [" + $script:ScenarioId + "] 结束: " + $verdict + "（失败项 " + $script:ScenarioFails + " · 耗时 " + $elapsed + " 秒）====")
}

# ---------------- 进程识别（服务 → nssm → supervisor → core） ----------------
function Get-ProcList {
    if (Get-Command Get-CimInstance -ErrorAction SilentlyContinue) {
        $l = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue
        if ($l -eq $null) { return @() }
        return @($l)
    }
    $l2 = Get-WmiObject Win32_Process -ErrorAction SilentlyContinue
    if ($l2 -eq $null) { return @() }
    return @($l2)
}

function Get-ServicePid {
    $svc = $null
    if (Get-Command Get-CimInstance -ErrorAction SilentlyContinue) {
        $svc = Get-CimInstance Win32_Service -Filter ("Name='" + $ServiceName + "'") -ErrorAction SilentlyContinue
    } else {
        $svc = Get-WmiObject Win32_Service -Filter ("Name='" + $ServiceName + "'") -ErrorAction SilentlyContinue
    }
    if ($svc -eq $null) { return -1 }
    return [int]$svc.ProcessId
}

function Get-ServiceState {
    $s = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
    if ($s -eq $null) { return "未安装" }
    return [string]$s.Status
}

function Get-ChildProcs([int]$parentPid) {
    $kids = @()
    foreach ($p in (Get-ProcList)) {
        if ([int]$p.ParentProcessId -eq $parentPid) { $kids += $p }
    }
    return ,$kids
}

function Get-SupervisorProc {
    $svcPid = Get-ServicePid
    if ($svcPid -lt 0) { return $null }
    foreach ($k in @(Get-ChildProcs $svcPid)) {
        if ($k.CommandLine -ne $null -and $k.CommandLine -match '--supervisor') { return $k }
    }
    return $null
}

function Get-CoreProcs {
    $sv = Get-SupervisorProc
    if ($sv -eq $null) { return @() }
    $res = @()
    foreach ($k in @(Get-ChildProcs ([int]$sv.ProcessId))) {
        if ($k.CommandLine -ne $null -and $k.CommandLine -match '-jar' -and $k.CommandLine -notmatch '--supervisor') { $res += $k }
    }
    return ,$res
}

function Show-Proc($p, [string]$tag) {
    Out-Log ("  [" + $tag + "] Name=" + $p.Name + " PID=" + $p.ProcessId + " PPID=" + $p.ParentProcessId)
    Out-Log ("  [" + $tag + "] CommandLine=" + $p.CommandLine)
}

# 终止前二次核对：按 PID 重取进程并核对 CommandLine 含预期标记，不过即拒杀
function Stop-VerifiedProcess($target, [string]$mustMatch, [string]$tag) {
    $fresh = $null
    foreach ($p in (Get-ProcList)) {
        if ([int]$p.ProcessId -eq [int]$target.ProcessId) { $fresh = $p; break }
    }
    if ($fresh -eq $null) {
        Out-Log ("  [安全核对] PID " + $target.ProcessId + " 已不存在，无需终止")
        return $false
    }
    if ($fresh.CommandLine -eq $null -or $fresh.CommandLine -notmatch $mustMatch) {
        Out-Log ("  [安全核对] 失败：PID " + $fresh.ProcessId + " 的 CommandLine 不含预期标记（" + $mustMatch + "），拒绝终止")
        Show-Proc $fresh "实际进程"
        return $false
    }
    Out-Log ("  [二次核对通过] 即将执行: taskkill /PID " + $fresh.ProcessId + " /F")
    Show-Proc $fresh $tag
    try {
        Stop-Process -Id $fresh.ProcessId -Force -ErrorAction Stop
        Out-Log ("  [终止] PID " + $fresh.ProcessId + " 强杀已发出")
        return $true
    } catch {
        Out-Log ("  [终止失败] PID " + $fresh.ProcessId + ": " + $_.Exception.Message)
        return $false
    }
}

# ---------------- 日志读取与轮询（偏移量语义：只认 offset 之后完整写出的行） ----------------
function Get-LogLength([string]$path) {
    if ($path -eq "" -or -not (Test-Path $path)) { return -1 }
    $fi = Get-Item $path -ErrorAction SilentlyContinue
    if ($fi -eq $null) { return -1 }
    return [long]$fi.Length
}

function Get-LogSliceBytes([string]$path, [long]$offset, [int]$count) {
    $fs = $null
    try {
        $fs = New-Object System.IO.FileStream -ArgumentList $path, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite
        $len = [long]$fs.Length
        if ($offset -ge $len) { return ,([byte[]]@()) }
        $take = $count
        if (($offset + $take) -gt $len) { $take = [int]($len - $offset) }
        if ($take -le 0) { return ,([byte[]]@()) }
        $fs.Seek($offset, [System.IO.SeekOrigin]::Begin) | Out-Null
        $buf = New-Object byte[] ($take)
        $readTotal = 0
        while ($readTotal -lt $take) {
            $n = $fs.Read($buf, $readTotal, ($take - $readTotal))
            if ($n -le 0) { break }
            $readTotal = $readTotal + $n
        }
        if ($readTotal -lt $take) {
            $buf2 = New-Object byte[] ($readTotal)
            [Array]::Copy($buf, $buf2, $readTotal)
            return ,$buf2
        }
        return ,$buf
    } catch {
        return ,([byte[]]@())
    } finally {
        if ($fs -ne $null) { $fs.Close() }
    }
}

function Get-LogTail([string]$path, [int]$maxBytes) {
    $len = Get-LogLength $path
    if ($len -le 0) { return "" }
    $take = $maxBytes
    if ($take -gt $len) { $take = [int]$len }
    $start = $len - $take
    $bytes = Get-LogSliceBytes $path $start $take
    if ($bytes.Length -le 0) { return "" }
    return [System.Text.Encoding]::UTF8.GetString($bytes, 0, $bytes.Length)
}

# 在 timeoutSec 内轮询 $fromOffset 之后新写入的完整行，等 pattern 出现；返回匹配行或 $null
function Wait-LogLine([string]$path, [string]$pattern, [int]$timeoutSec, [long]$fromOffset) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    $scan = $fromOffset
    if ($scan -lt 0) { $scan = 0 }
    while ((Get-Date) -lt $deadline) {
        $len = Get-LogLength $path
        if ($len -lt 0) { Start-Sleep -Seconds 1; continue }
        if ($len -lt $scan) { $scan = 0; continue }   # 文件轮转变小：从头扫
        if ($len -gt $scan) {
            $want = $len - $scan
            if ($want -gt 2097152) { $want = 2097152 }
            $bytes = Get-LogSliceBytes $path $scan ([int]$want)
            if ($bytes.Length -gt 0) {
                # 只处理到最后一个换行字节为止：末段可能是写了一半的行，留给下轮
                $cut = -1
                for ($j = $bytes.Length - 1; $j -ge 0; $j--) {
                    if ($bytes[$j] -eq 10) { $cut = $j; break }
                }
                if ($cut -ge 0) {
                    $text = [System.Text.Encoding]::UTF8.GetString($bytes, 0, ($cut + 1))
                    foreach ($line in ($text -split "`r?`n")) {
                        if ($line -match $pattern) { return $line }
                    }
                    $scan = $scan + $cut + 1
                } elseif ($bytes.Length -ge 1048576) {
                    $scan = $scan + $bytes.Length   # 单条半行超 1MB（异常长行），跳过防死循环
                }
            }
        }
        Start-Sleep -Seconds 1
    }
    return $null
}

# ---------------- HTTP（HttpWebRequest，PS2 兼容） ----------------
# 返回 @{ Ok=是否拿到HTTP响应; Status=状态码(0=无); Body=响应体; Error=传输层错误 }
function Invoke-Http([string]$Url, [string]$Method, [string]$Body, [string]$BearerToken, [int]$TimeoutSec) {
    $result = @{ Ok = $false; Status = 0; Body = ""; Error = "" }
    $req = $null
    try {
        $req = [System.Net.HttpWebRequest]::Create($Url)
        $req.Method = $Method
        $req.Timeout = $TimeoutSec * 1000
        $req.ReadWriteTimeout = $TimeoutSec * 1000
        $req.AllowAutoRedirect = $false
        if ($BearerToken -ne "") { $req.Headers.Add("Authorization", "Bearer " + $BearerToken) }
        if ($Body -ne "") {
            $bytes = [System.Text.Encoding]::UTF8.GetBytes($Body)
            $req.ContentType = "application/json"
            $req.ContentLength = [long]$bytes.Length
            $rs = $req.GetRequestStream()
            $rs.Write($bytes, 0, $bytes.Length)
            $rs.Close()
        }
        $resp = $req.GetResponse()
        $result.Status = [int]$resp.StatusCode
        $sr = New-Object System.IO.StreamReader -ArgumentList $resp.GetResponseStream(), [System.Text.Encoding]::UTF8
        $result.Body = $sr.ReadToEnd()
        $sr.Close()
        $resp.Close()
        $result.Ok = $true
    } catch [System.Net.WebException] {
        $resp2 = $null
        try { $resp2 = [System.Net.HttpWebResponse]$_.Exception.Response } catch { $resp2 = $null }
        if ($resp2 -ne $null) {
            $result.Status = [int]$resp2.StatusCode
            $result.Ok = $true
            try {
                $sr2 = New-Object System.IO.StreamReader -ArgumentList $resp2.GetResponseStream(), [System.Text.Encoding]::UTF8
                $result.Body = $sr2.ReadToEnd()
                $sr2.Close()
            } catch { }
        } else {
            $result.Error = $_.Exception.Message
        }
    } catch {
        $result.Error = $_.Exception.Message
    }
    return $result
}

function Wait-ApiAlive([int]$timeoutSec) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while ((Get-Date) -lt $deadline) {
        $r = Invoke-Http ($ApiBase + "/core-api/integrations") "GET" "" "" 5
        if ($r.Ok -and ($r.Status -eq 200 -or $r.Status -eq 401)) {
            $script:LastApiStatus = "HTTP " + $r.Status
            return $true
        }
        Start-Sleep -Seconds 2
    }
    $r2 = Invoke-Http ($ApiBase + "/core-api/integrations") "GET" "" "" 5
    if ($r2.Error -ne "") { $script:LastApiStatus = $r2.Error } else { $script:LastApiStatus = "HTTP " + $r2.Status }
    return $false
}

function Get-LoginToken([string]$user, [string]$pass) {
    $body = '{"username":"' + $user + '","password":"' + $pass + '"}'
    $r = Invoke-Http ($ApiBase + "/core-api/auth/login") "POST" $body "" 10
    if (-not $r.Ok -or $r.Status -ne 200) {
        Out-Log ("  [登录失败] HTTP " + $r.Status + " " + $r.Error + " body=" + $r.Body)
        return ""
    }
    $m = [regex]::Match($r.Body, '"token"\s*:\s*"([^"]+)"')
    if ($m.Success) { return $m.Groups[1].Value }
    Out-Log ("  [登录失败] 响应里没有 token: " + $r.Body)
    return ""
}

# ---------------- 场景 ----------------

# W-a 杀 core 子进程自愈
function Invoke-ScenarioA {
    Start-Scenario "W-a" "杀 core 子进程自愈"
    $cores = @(Get-CoreProcs)
    if ($cores.Count -ne 1) {
        Record-Check "前提: 恰好识别到 1 个 core 进程" "count=1（-jar 且非 --supervisor）" ("count=" + $cores.Count + "（先确认服务在跑: -Scenario D）") ($cores.Count -eq 1)
        Finish-Scenario
        return
    }
    $oldPid = [int]$cores[0].ProcessId
    Show-Proc $cores[0] "目标 core"
    $off = Get-LogLength $script:SupLogPath
    if (-not (Stop-VerifiedProcess $cores[0] '-jar' "W-a 目标")) {
        Record-Check "终止 core 进程" "按核实 PID 强杀成功" "二次核对或终止失败，场景中止" $false
        Finish-Scenario
        return
    }
    $decision = Wait-LogLine $script:SupLogPath 'cause=PROCESS_EXIT.*宣告=无.*动作=RESTART_AFTER' 40 $off
    if ($decision -eq $null) {
        Record-Check "决策行出现" "数秒内出现 决策 cause=PROCESS_EXIT … 宣告=无 … 动作=RESTART_AFTER 退避=…ms" "40 秒内未出现" $false
    } else {
        Record-Check "决策行出现（硬杀无宣告 → 计失败退避重起）" "决策 cause=PROCESS_EXIT … 宣告=无 … 动作=RESTART_AFTER 退避=1000ms(或按失败史 5000/15000)" $decision $true
    }
    $runLine = Wait-LogLine $script:SupLogPath 'RUN runId=.*version=' $script:BootTimeoutSec $off
    $newPidOk = $false
    if ($runLine -ne $null) {
        $m = [regex]::Match($runLine, ' pid=(\d+)')
        if ($m.Success -and [int]$m.Groups[1].Value -ne $oldPid) { $newPidOk = $true }
    }
    $expectTxt = "新 RUN 行且 pid 不等于 " + $oldPid
    Record-Check "新 core 已起（新 runId/pid）" $expectTxt ("" + $runLine + "；旧PID=" + $oldPid) $newPidOk
    $bootLine = Wait-LogLine $script:SupLogPath 'core BOOT_OK（runId=.*），进入 RUNNING' 60 $off
    if ($bootLine -eq $null) { $bootLine = Wait-LogLine $script:SupLogPath 'BOOT_OK runId=.*version=' $script:BootTimeoutSec $off }
    Record-Check "BOOT_OK + 进入 RUNNING" "core BOOT_OK（runId=…），进入 RUNNING" ("" + $bootLine) ($bootLine -ne $null)
    if (Wait-ApiAlive $script:BootTimeoutSec) {
        Record-Check "API 恢复" "GET /core-api/integrations 答 401 或 200" ($script:LastApiStatus) $true
    } else {
        Record-Check "API 恢复" "GET /core-api/integrations 答 401 或 200" ($script:LastApiStatus) $false
    }
    Record-Check "服务未被 NSSM 重启" "服务状态 RUNNING（supervisor 一直活着）" ("当前状态=" + (Get-ServiceState)) ((Get-ServiceState) -eq "Running")
    Finish-Scenario
}

# W-b 页内重启
function Invoke-ScenarioB {
    Start-Scenario "W-b" "页内重启（RESTART_REQUESTED → 立即重起）"
    $cores = @(Get-CoreProcs)
    if ($cores.Count -ne 1) {
        Record-Check "前提: 恰好识别到 1 个 core 进程" "count=1" ("count=" + $cores.Count) $false
        Finish-Scenario
        return
    }
    $oldPid = [int]$cores[0].ProcessId
    $off = Get-LogLength $script:SupLogPath
    if ($AdminUser -ne "" -and $AdminPass -ne "") {
        $token = Get-LoginToken $AdminUser $AdminPass
        if ($token -ne "") {
            $r = Invoke-Http ($ApiBase + "/core-api/system/restart") "POST" '{"delaySeconds":2}' $token 10
            $codeOk = ([regex]::IsMatch($r.Body, '"code"\s*:\s*200'))
            Record-Check "重启接口受理" "POST /core-api/system/restart → body code=200" ("HTTP " + $r.Status + " body=" + $r.Body) ($r.Ok -and $r.Status -eq 200 -and $codeOk)
        } else {
            Record-Check "重启接口受理" "登录拿 token 后调重启接口" "登录失败，场景中止" $false
            Finish-Scenario
            return
        }
    } else {
        Record-Note "未提供 -AdminUser/-AdminPass：请在管理页面登录后点「重启」，完成后按回车继续等待日志判定"
        Read-Host "  页内重启已触发后按回车"
    }
    $exitLine = Wait-LogLine $script:SupLogPath 'EXIT reason=RESTART_REQUESTED code=21' 30 $off
    Record-Check "core 宣告页内重启" "EXIT reason=RESTART_REQUESTED code=21" ("" + $exitLine) ($exitLine -ne $null)
    $decision = Wait-LogLine $script:SupLogPath '宣告=RESTART_REQUESTED.*动作=RESTART_AFTER 退避=0ms' 20 $off
    Record-Check "决策：立即重起不计失败" "决策 cause=PROCESS_EXIT 进程退出码=21 宣告=RESTART_REQUESTED … 动作=RESTART_AFTER 退避=0ms" ("" + $decision) ($decision -ne $null)
    $runLine = Wait-LogLine $script:SupLogPath 'RUN runId=.*version=' $script:BootTimeoutSec $off
    $newPidOk = $false
    if ($runLine -ne $null) {
        $m = [regex]::Match($runLine, ' pid=(\d+)')
        if ($m.Success -and [int]$m.Groups[1].Value -ne $oldPid) { $newPidOk = $true }
    }
    $expectTxt2 = "新 RUN 行且 pid 不等于 " + $oldPid
    Record-Check "新 core 已起（PID 变化）" $expectTxt2 ("" + $runLine) $newPidOk
    if (Wait-ApiAlive $script:BootTimeoutSec) {
        Record-Check "API 恢复" "401/200" ($script:LastApiStatus) $true
    } else {
        Record-Check "API 恢复" "401/200" ($script:LastApiStatus) $false
    }
    Finish-Scenario
}

# W-c 服务停止（优雅停机）
function Invoke-ScenarioC {
    Start-Scenario "W-c" "服务停止 nssm stop（优雅停机）"
    if ((Get-ServiceState) -ne "Running") {
        Record-Check "前提: 服务在跑" "状态=Running" ("状态=" + (Get-ServiceState)) $false
        Finish-Scenario
        return
    }
    $off = Get-LogLength $script:SupLogPath
    if ($script:NssmExe -ne "" -and (Test-Path $script:NssmExe)) {
        Out-Log ("  执行: nssm stop " + $ServiceName)
        & $script:NssmExe stop $ServiceName | Out-Null
    } else {
        Out-Log ("  执行: net stop " + $ServiceName)
        net stop $ServiceName | Out-Null
    }
    $hook = Wait-LogLine $script:SupLogPath '停机 hook：发送 STOP' 30 $off
    Record-Check "supervisor 停机 hook 发 STOP" "停机 hook：发送 STOP（优雅停机唯一通道），等待 core 退出 ≤ 110000ms" ("" + $hook) ($hook -ne $null)
    $exitLine = Wait-LogLine $script:SupLogPath 'EXIT reason=SHUTDOWN_REQUESTED code=25' $script:StopTimeoutSec $off
    Record-Check "core 宣告停机" "EXIT reason=SHUTDOWN_REQUESTED code=25" ("" + $exitLine) ($exitLine -ne $null)
    $complete = Wait-LogLine $script:SupLogPath 'SHUTDOWN_SEQUENCE_COMPLETE' $script:StopTimeoutSec $off
    Record-Check "六段停机编排完整走完" "SHUTDOWN_SEQUENCE_COMPLETE totalElapsedMs=… stages=…" ("" + $complete) ($complete -ne $null)
    $done = Wait-LogLine $script:SupLogPath '停机 hook 完成：core 已退出' $script:StopTimeoutSec $off
    Record-Check "supervisor 收尾完成" "停机 hook 完成：core 已退出，通道收尾完毕" ("" + $done) ($done -ne $null)
    $recent = Get-LogTail $script:SupLogPath 2097152
    $hasIncomplete = ([regex]::IsMatch($recent, 'SHUTDOWN_SEQUENCE_INCOMPLETE'))
    $forceKilled = ([regex]::IsMatch($recent, '强杀完成|超过停机预算'))
    $badBoth = ($hasIncomplete -or $forceKilled)
    Record-Check "无 INCOMPLETE / 无强杀" "近期日志无 SHUTDOWN_SEQUENCE_INCOMPLETE、无「强杀完成 / 超过停机预算」" ("INCOMPLETE命中=" + $hasIncomplete + " 强杀命中=" + $forceKilled) (-not $badBoth)
    $deadline = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $deadline) {
        if ((Get-SupervisorProc) -eq $null -and @(Get-CoreProcs).Count -eq 0) { break }
        Start-Sleep -Seconds 2
    }
    $svGone = ((Get-SupervisorProc) -eq $null)
    $coreGone = (@(Get-CoreProcs).Count -eq 0)
    Record-Check "两个 JVM 都退出" "supervisor 与 core 进程均消失" ("supervisor消失=" + $svGone + " core消失=" + $coreGone) ($svGone -and $coreGone)
    Start-Sleep -Seconds 10
    $st = Get-ServiceState
    Record-Check "服务已停且不被拉起" "状态=Stopped 且 10 秒后仍 Stopped" ("状态=" + $st) ($st -eq "Stopped")
    Record-Note "待证点④：请顺手记录 supervisor JVM 实际退出码（sc query " + $ServiceName + " 的 WIN32_EXIT_CODE / 事件查看器），仅记录不判定"
    Record-Note "待证点①：请核对上面日志片段是否同时含 supervisor 的「停机 hook」行与 core 自身的停机编排行（Ctrl+C 双达则两边都有，STOP 为冗余）"
    Finish-Scenario
}

# W-d 服务启动
function Invoke-ScenarioD {
    Start-Scenario "W-d" "服务启动"
    if ((Get-ServiceState) -eq "Running") {
        Record-Note "服务已在跑：先停掉再验证启动（等优雅停机完成，最多 150 秒）"
        if ($script:NssmExe -ne "" -and (Test-Path $script:NssmExe)) {
            & $script:NssmExe stop $ServiceName | Out-Null
        } else {
            net stop $ServiceName | Out-Null
        }
        $dl = (Get-Date).AddSeconds($script:StopTimeoutSec)
        while ((Get-Date) -lt $dl) {
            if ((Get-ServiceState) -ne "Running") { break }
            Start-Sleep -Seconds 2
        }
    }
    $off = Get-LogLength $script:SupLogPath
    if ($off -lt 0) { $off = 0 }
    if ($script:NssmExe -ne "" -and (Test-Path $script:NssmExe)) {
        Out-Log ("  执行: nssm start " + $ServiceName)
        & $script:NssmExe start $ServiceName | Out-Null
    } else {
        Out-Log ("  执行: net start " + $ServiceName)
        net start $ServiceName | Out-Null
    }
    $l1 = Wait-LogLine $script:SupLogPath 'supervisor 启动 pid=' $script:BootTimeoutSec $off
    Record-Check "① supervisor 启动行" "supervisor 启动 pid=… java=1.8.0_… 启动命令=<jar路径> --supervisor" ("" + $l1) ($l1 -ne $null)
    $l2 = Wait-LogLine $script:SupLogPath 'RUN runId=.*jar=.*version=' 90 $off
    Record-Check "② RUN 行" "RUN runId=<uuid> pid=<corePid> jar=<jar路径> version=<版本>" ("" + $l2) ($l2 -ne $null)
    $l3 = Wait-LogLine $script:SupLogPath 'BOOT_OK runId=.*bootMs=.*version=' $script:BootTimeoutSec $off
    Record-Check "③ BOOT_OK 行" "BOOT_OK runId=<uuid> bootMs=<毫秒> version=<版本>" ("" + $l3) ($l3 -ne $null)
    $l4 = Wait-LogLine $script:SupLogPath 'core BOOT_OK（runId=.*），进入 RUNNING' 60 $off
    Record-Check "④ 进入 RUNNING" "core BOOT_OK（runId=…），进入 RUNNING" ("" + $l4) ($l4 -ne $null)
    if (Wait-ApiAlive $script:BootTimeoutSec) {
        Record-Check "API 存活" "GET /core-api/integrations 答 401 或 200" ($script:LastApiStatus) $true
    } else {
        Record-Check "API 存活" "401 或 200" ($script:LastApiStatus) $false
    }
    Record-Check "服务状态" "Running" ("状态=" + (Get-ServiceState)) ((Get-ServiceState) -eq "Running")
    Finish-Scenario
}

# W-e supervisor 自身被杀
function Invoke-ScenarioE {
    Start-Scenario "W-e" "supervisor 自身被杀 → NSSM 重拉 + 孤儿 core 清理"
    $sv = Get-SupervisorProc
    if ($sv -eq $null) {
        Record-Check "前提: 识别到 supervisor 进程" "服务子进程含 --supervisor" "未识别到（先 -Scenario D 起服务）" $false
        Finish-Scenario
        return
    }
    $cores = @(Get-CoreProcs)
    if ($cores.Count -lt 1) {
        Record-Check "前提: 识别到 core 进程" "count>=1" ("count=" + $cores.Count) $false
        Finish-Scenario
        return
    }
    $oldSvPid = [int]$sv.ProcessId
    $oldCorePids = @()
    foreach ($c in $cores) { $oldCorePids += [int]$c.ProcessId }
    Show-Proc $sv "目标 supervisor"
    foreach ($c in $cores) { Show-Proc $c "当时 core" }
    $off = Get-LogLength $script:SupLogPath
    $appOff = Get-LogLength $script:AppLogPath
    if (-not (Stop-VerifiedProcess $sv '--supervisor' "W-e 目标")) {
        Record-Check "终止 supervisor 进程" "按核实 PID 强杀成功" "二次核对或终止失败，场景中止" $false
        Finish-Scenario
        return
    }
    $newSv = $null
    $deadline = (Get-Date).AddSeconds(90)
    while ((Get-Date) -lt $deadline) {
        $cand = Get-SupervisorProc
        if ($cand -ne $null -and [int]$cand.ProcessId -ne $oldSvPid) { $newSv = $cand; break }
        Start-Sleep -Seconds 1
    }
    $expectSv = "90 秒内新 supervisor 出现且 PID 不等于 " + $oldSvPid
    Record-Check "NSSM 重拉 supervisor（新 PID）" $expectSv ("新 PID=" + ($(if ($newSv -ne $null) { $newSv.ProcessId } else { "无" }))) ($newSv -ne $null)
    $bootLine = Wait-LogLine $script:SupLogPath 'supervisor 启动 pid=' 60 $off
    Record-Note ("新 supervisor 启动行: " + $bootLine)
    $oldGone = $false
    $deadline2 = (Get-Date).AddSeconds($script:BootTimeoutSec)
    while ((Get-Date) -lt $deadline2) {
        $now = @(Get-CoreProcs)
        $hasOld = $false
        foreach ($c in $now) {
            foreach ($op in $oldCorePids) { if ([int]$c.ProcessId -eq $op) { $hasOld = $true } }
        }
        if (-not $hasOld) { $oldGone = $true; break }
        Start-Sleep -Seconds 2
    }
    $expectOld = "旧 core PID（" + ($oldCorePids -join ",") + "）不复存在"
    Record-Check "孤儿 core 被清掉（树杀或 EOF 自退）" $expectOld ("消失=" + $oldGone) $oldGone
    Start-Sleep -Seconds 10
    $final = @(Get-CoreProcs)
    Record-Check "最终恰好 1 个 core 进程" "count=1" ("count=" + $final.Count) ($final.Count -eq 1)
    $runLine = Wait-LogLine $script:SupLogPath 'RUN runId=.*version=' 120 $off
    Record-Note ("新 supervisor 下的 RUN 行: " + $runLine)
    if (Wait-ApiAlive $script:BootTimeoutSec) {
        Record-Check "API 恢复" "401/200" ($script:LastApiStatus) $true
    } else {
        Record-Check "API 恢复" "401/200" ($script:LastApiStatus) $false
    }
    if ($script:AppLogPath -ne "" -and (Test-Path $script:AppLogPath)) {
        $selfStop = Wait-LogLine $script:AppLogPath 'SHUTDOWN_SEQUENCE_(COMPLETE|INCOMPLETE)' 120 $appOff
        if ($selfStop -ne $null) {
            Record-Note ("待证点② 路径=EOF 自退（core 走了优雅停机，见 app.log: " + $selfStop + "）")
        } else {
            Record-Note "待证点② 路径=树杀（app.log 无停机编排完成行，core 被硬杀无优雅窗——设计 §8 已接受边界）"
        }
    } else {
        Record-Note "待证点② 无法判定路径（未找到 app.log，可传 -AppLog 指定）——不影响 PASS/FAIL"
    }
    Finish-Scenario
}

# W-f 重启机器后自启（重开机后人工执行本检查）
function Invoke-ScenarioF {
    Start-Scenario "W-f" "重启机器后服务自启（登录后执行本检查）"
    $st = Get-ServiceState
    Record-Check "服务状态" "Running（无需人工启动）" ("状态=" + $st) ($st -eq "Running")
    $sv = Get-SupervisorProc
    $cores = @(Get-CoreProcs)
    $expectTree = "nssm → java(--supervisor) → java(-jar)，core 恰好 1 个"
    Record-Check "进程树完整" $expectTree ("supervisor在=" + ($sv -ne $null) + " core数=" + $cores.Count) (($sv -ne $null) -and ($cores.Count -eq 1))
    $len = Get-LogLength $script:SupLogPath
    $off = 0
    if ($len -gt 100000) { $off = $len - 100000 }
    $l1 = Wait-LogLine $script:SupLogPath 'supervisor 启动 pid=' 30 $off
    Record-Note ("启动行（请人工核对时间戳早于本次登录时刻）: " + $l1)
    if (Wait-ApiAlive 60) {
        Record-Check "API 存活" "401/200" ($script:LastApiStatus) $true
    } else {
        Record-Check "API 存活" "401/200" ($script:LastApiStatus) $false
    }
    Record-Note "自启时刻取证：事件查看器 System 日志 Event ID 7045/6005 时间，或上面启动行时间戳早于登录时间"
    Finish-Scenario
}

# W-g 非 ASCII 路径（先把部署根挪到中文目录重装服务、起服务后执行本检查）
function Invoke-ScenarioG {
    Start-Scenario "W-g" "非 ASCII 部署根（先按 README 把部署根挪到中文目录并重装服务）"
    $len = Get-LogLength $script:SupLogPath
    $off = 0
    if ($len -gt 100000) { $off = $len - 100000 }
    $runLine = Wait-LogLine $script:SupLogPath 'RUN runId=.*jar=.*version=' 20 $off
    if ($runLine -eq $null) {
        Record-Check "前提: 有本轮 RUN 行" "RUN runId=… jar=… version=…" "日志近期未出现（先 -Scenario D）" $false
        Finish-Scenario
        return
    }
    $m = [regex]::Match($runLine, ' jar=(.*) version=')
    $jar = ""
    if ($m.Success) { $jar = $m.Groups[1].Value }
    $nonAscii = $false
    if ($jar -ne "") { $nonAscii = [regex]::IsMatch($jar, '[^\u0000-\u007F]') }
    Record-Check "jar 路径含中文且完整" "jar= 路径含非 ASCII 字符且无截断" ("jar=" + $jar) $nonAscii
    $boot = Wait-LogLine $script:SupLogPath 'BOOT_OK runId=.*version=' 180 $off
    Record-Check "BOOT_OK 正常" "BOOT_OK runId=… bootMs=… version=<版本>" ("" + $boot) ($boot -ne $null)
    if (Wait-ApiAlive $script:BootTimeoutSec) {
        Record-Check "API 存活" "401/200" ($script:LastApiStatus) $true
    } else {
        Record-Check "API 存活" "401/200" ($script:LastApiStatus) $false
    }
    Record-Note "请再用 UTF-8 编辑器目检 RUN 行中文路径逐字正确（脚本只判『含非 ASCII』，逐字正确需人眼）"
    Finish-Scenario
}

# ---------------- 入口 ----------------
function Show-Usage {
    Write-Host "用法: scenarios.ps1 -Scenario A|B|C|D|E|F|G 或 -All"
    Write-Host "  A 杀core自愈   B 页内重启   C 服务停止   D 服务启动   E 杀supervisor   F 重启后自启(重开机后跑)   G 非ASCII路径(挪目录重装后跑)"
    Write-Host "  -All = 顺序 A,B,C,D,E（C 停 D 起 E 杀；F/G 需人工前置动作，单跑）"
    Write-Host ("当前参数: ServiceName=" + $ServiceName + " ApiBase=" + $ApiBase + " 日志=" + $script:SupLogPath)
}

# 定位 supervisor 日志（NSSM AppStdout）
$script:SupLogPath = $SupervisorLog
if ($script:SupLogPath -eq "" -and $NssmExe -ne "" -and (Test-Path $NssmExe)) {
    $nout = & $NssmExe get $ServiceName AppStdout 2>$null
    if ($nout -ne $null) {
        $m = [regex]::Match(($nout -join "`n"), '([A-Za-z]:\\[^\r\n]+)')
        if ($m.Success) { $script:SupLogPath = $m.Groups[1].Value.Trim() }
    }
}
if ($script:SupLogPath -eq "") {
    Write-Host "[错误] 无法定位 supervisor 日志（NSSM AppStdout）。请传 -SupervisorLog <core-api.log 完整路径>，或传 -NssmExe 让脚本自 nssm get 读取。" -ForegroundColor Red
    Show-Usage
    exit 1
}
if ($script:AppLogPath -eq "") {
    $script:AppLogPath = $AppLog
}
if ($script:AppLogPath -eq "" -and $script:SupLogPath -ne "") {
    $script:AppLogPath = (Join-Path (Split-Path -Parent $script:SupLogPath) "app.log")
}
if (-not (Test-Path $script:SupLogPath)) {
    Write-Host ("[提示] 日志文件尚不存在（服务未跑过或路径有误）: " + $script:SupLogPath + " —— 若是首次启动场景 W-d 会等它出现")
}

# 结果文件
$script:ResultFile = Join-Path $script:ScriptDir ("results-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".txt")
("=== ECAT supervisor Windows 场景测试 " + (Get-Date -Format "yyyy-MM-dd HH:mm:ss") + " ===") | Out-File -FilePath $script:ResultFile -Encoding UTF8

# 环境自报
$psVer = "未知"
try { $psVer = [string]$PSVersionTable.PSVersion } catch { $psVer = "PS1.x(无版本表)" }
$osCap = "未知"
try {
    if (Get-Command Get-CimInstance -ErrorAction SilentlyContinue) {
        $osCap = [string](Get-CimInstance Win32_OperatingSystem -ErrorAction SilentlyContinue).Caption
    } else {
        $osCap = [string](Get-WmiObject Win32_OperatingSystem -ErrorAction SilentlyContinue).Caption
    }
} catch { $osCap = "未知" }
$ident = [System.Security.Principal.WindowsIdentity]::GetCurrent()
$princ = New-Object System.Security.Principal.WindowsPrincipal($ident)
$isAdmin = $princ.IsInRole([System.Security.Principal.WindowsBuiltInRole]::Administrator)
Out-Log ("环境: " + $osCap + " | PowerShell " + $psVer + " | 管理员=" + $isAdmin + " | 服务=" + $ServiceName + "（状态=" + (Get-ServiceState) + "）")
if (-not $isAdmin) {
    Out-Log "[警告] 当前不是管理员权限：nssm stop/start、杀服务子进程会失败。请以管理员身份重跑。"
}

# 分发
if ($All) {
    Invoke-ScenarioA
    Invoke-ScenarioB
    Invoke-ScenarioC
    Invoke-ScenarioD
    Invoke-ScenarioE
} elseif ($Scenario -eq "A") {
    Invoke-ScenarioA
} elseif ($Scenario -eq "B") {
    Invoke-ScenarioB
} elseif ($Scenario -eq "C") {
    Invoke-ScenarioC
} elseif ($Scenario -eq "D") {
    Invoke-ScenarioD
} elseif ($Scenario -eq "E") {
    Invoke-ScenarioE
} elseif ($Scenario -eq "F") {
    Invoke-ScenarioF
} elseif ($Scenario -eq "G") {
    Invoke-ScenarioG
} else {
    Show-Usage
}

Out-Log ""
Out-Log ("结果文件: " + $script:ResultFile)
Write-Host ("结果文件: " + $script:ResultFile)
