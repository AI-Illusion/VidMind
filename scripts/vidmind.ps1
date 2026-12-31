param(
  [Parameter(Mandatory = $true)]
  [ValidateSet('start', 'stop', 'status')]
  [string]$Action,
  [switch]$NoBrowser
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$RootDir = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$EnvFile = Join-Path $RootDir '.env'
$LogDir = Join-Path $RootDir 'logs'
$PidFile = Join-Path $RootDir '.vidmind-pids.json'

function Write-Step([string]$Msg) {
  Write-Host "`n==> $Msg" -ForegroundColor Cyan
}

function Write-Ok([string]$Msg) {
  Write-Host "    [OK] $Msg" -ForegroundColor Green
}

function Write-WarnLine([string]$Msg) {
  Write-Host "    [!] $Msg" -ForegroundColor Yellow
}

function Load-DotEnv([string]$Path) {
  $map = @{}
  if (-not (Test-Path -LiteralPath $Path)) {
    throw "未找到配置文件: $Path，请先复制 .env.example 为 .env 并填入配置。"
  }
  foreach ($raw in Get-Content -LiteralPath $Path -Encoding UTF8) {
    $line = $raw.Trim()
    if (-not $line -or $line.StartsWith('#') -or -not $line.Contains('=')) { continue }
    $idx = $line.IndexOf('=')
    $k = $line.Substring(0, $idx).Trim()
    $v = $line.Substring($idx + 1).Trim()
    if (($v.StartsWith("'") -and $v.EndsWith("'")) -or ($v.StartsWith('"') -and $v.EndsWith('"'))) {
      $v = $v.Substring(1, $v.Length - 2)
    }
    $map[$k] = $v
    [System.Environment]::SetEnvironmentVariable($k, $v, 'Process')
  }
  if ($map.ContainsKey('JAVA_HOME') -and $map['JAVA_HOME']) {
    $javaBin = Join-Path $map['JAVA_HOME'] 'bin'
    if (Test-Path -LiteralPath $javaBin) {
      $env:PATH = "$javaBin;$env:PATH"
    }
  }
  return $map
}

function Test-PortListening([int]$Port) {
  $conn = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
  return $null -ne $conn
}

function Get-ListeningPids([int]$Port) {
  $conns = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
  if (-not $conns) { return @() }
  return ($conns | Select-Object -ExpandProperty OwningProcess -Unique)
}

function Stop-ProcessTree([int]$ProcessId) {
  if ($ProcessId -le 0) { return }
  $exists = Get-Process -Id $ProcessId -ErrorAction SilentlyContinue
  if ($exists) {
    & taskkill.exe /PID $ProcessId /T /F 2>&1 | Out-Null
  }
}

function Stop-RecordedLauncher([int]$ProcessId, [string]$Started) {
  if ($ProcessId -le 0 -or !$Started) { return }
  $proc = Get-Process -Id $ProcessId -ErrorAction SilentlyContinue
  if ($proc -and $proc.ProcessName -eq 'cmd' -and [string]$proc.StartTime.ToFileTimeUtc() -eq $Started) {
    Stop-ProcessTree $ProcessId
  }
}

function Ensure-DockerRunning {
  $prevPref = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try {
    docker info 2>&1 | Out-Null
    if ($LASTEXITCODE -eq 0) {
      Write-Ok 'Docker 引擎已运行'
      return
    }
    Write-WarnLine 'Docker 引擎未启动，正在自动拉起 Docker Desktop…'
    $dockerExe = 'C:\Program Files\Docker\Docker\Docker Desktop.exe'
    if (Test-Path -LiteralPath $dockerExe) {
      Start-Process -FilePath $dockerExe | Out-Null
    } else {
      Start-Process -FilePath 'docker' -ArgumentList 'desktop', 'start' -WindowStyle Hidden | Out-Null
    }
    $deadline = (Get-Date).AddSeconds(90)
    while ((Get-Date) -lt $deadline) {
      Start-Sleep -Seconds 3
      docker info 2>&1 | Out-Null
      if ($LASTEXITCODE -eq 0) {
        Write-Ok 'Docker 引擎启动完成'
        return
      }
      Write-Host '.' -NoNewline
    }
    throw '等待 Docker Desktop 启动超时（90 秒），请手动打开 Docker Desktop 后重试。'
  } finally {
    $ErrorActionPreference = $prevPref
  }
}

function Wait-HttpOk([string]$Url, [int]$TimeoutSeconds, [string]$Label) {
  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  while ((Get-Date) -lt $deadline) {
    try {
      $resp = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 3
      if ($resp.StatusCode -ge 200 -and $resp.StatusCode -lt 300) {
        Write-Ok "$Label 已就绪 ($Url)"
        return $true
      }
    } catch {
      # Still booting
    }
    Start-Sleep -Seconds 2
  }
  return $false
}

function Start-VidMind {
  $envMap = Load-DotEnv $EnvFile
  $serverPort = if ($envMap['SERVER_PORT']) { [int]$envMap['SERVER_PORT'] } else { 9090 }
  $frontPort = 5173
  New-Item -ItemType Directory -Force -Path $LogDir | Out-Null

  Write-Step '[1/3] 启动 Docker 中间件 (MySQL / Redis / MinIO / RocketMQ / Qdrant / ASR)'
  Ensure-DockerRunning
  Push-Location $RootDir
  try {
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    if (docker compose ps -q --status running backend frontend) { throw "Run stop-docker.bat before native development." }
    docker compose --env-file $EnvFile up -d --no-recreate --wait --wait-timeout 240 mysql redis minio qdrant rmqnamesrv rmqbroker asr
    $composeExit = $LASTEXITCODE
    $ErrorActionPreference = $prevPref
    if ($composeExit -ne 0) {
      throw "docker compose up 失败 (exit=$composeExit)"
    }
    Write-Ok '中间件容器已全部启动'
  } finally {
    Pop-Location
  }

  $saved = @{
    serverPort  = $serverPort
    frontPort   = $frontPort
    backendPid  = $null
    frontendPid = $null
  }

  Write-Step "[2/3] 启动 Spring Boot 后端 (端口 $serverPort)"
  if (Test-PortListening $serverPort) {
    Write-Ok "后端端口 $serverPort 已在运行，跳过重复启动"
  } else {
    $backendOut = Join-Path $LogDir 'backend.log'
    $backendErr = Join-Path $LogDir 'backend.err.log'
    $serverDir = Join-Path $RootDir 'server'
    $mvnw = Join-Path $serverDir 'mvnw.cmd'
    $backendProc = Start-Process `
      -FilePath 'cmd.exe' `
      -ArgumentList '/c', "`"$mvnw`" spring-boot:run" `
      -WorkingDirectory $serverDir `
      -WindowStyle Hidden `
      -RedirectStandardOutput $backendOut `
      -RedirectStandardError $backendErr `
      -PassThru
    $saved.backendPid = $backendProc.Id
    $saved.backendStarted = [string]$backendProc.StartTime.ToFileTimeUtc()
    Write-Host "    后端进程已启动 (PID=$($backendProc.Id))，正在等待服务就绪…"
    if (-not (Wait-HttpOk "http://127.0.0.1:$serverPort/health" 120 'Spring Boot 后端')) {
      throw "后端在 120 秒内未就绪，请检查日志: $backendOut 与 $backendErr"
    }
  }

  Write-Step "[3/3] 启动 Vue 3 前端工作台 (端口 $frontPort)"
  if (Test-PortListening $frontPort) {
    Write-Ok "前端端口 $frontPort 已在运行，跳过重复启动"
  } else {
    $frontendOut = Join-Path $LogDir 'frontend.log'
    $frontendErr = Join-Path $LogDir 'frontend.err.log'
    $clientDir = Join-Path $RootDir 'client'
    $frontendProc = Start-Process `
      -FilePath 'cmd.exe' `
      -ArgumentList '/c', 'npm run dev' `
      -WorkingDirectory $clientDir `
      -WindowStyle Hidden `
      -RedirectStandardOutput $frontendOut `
      -RedirectStandardError $frontendErr `
      -PassThru
    $saved.frontendPid = $frontendProc.Id
    $saved.frontendStarted = [string]$frontendProc.StartTime.ToFileTimeUtc()
    Write-Host "    前端进程已启动 (PID=$($frontendProc.Id))，正在等待服务就绪…"
    if (-not (Wait-HttpOk "http://localhost:$frontPort" 45 'Vue 3 前端')) {
      throw "前端在 45 秒内未就绪，请检查日志: $frontendOut 与 $frontendErr"
    }
  }

  $saved | ConvertTo-Json | Set-Content -LiteralPath $PidFile -Encoding UTF8

  Write-Host "`n==============================================" -ForegroundColor Green
  Write-Host "  VidMind 启动完成！" -ForegroundColor Green
  Write-Host "  前端地址: http://localhost:$frontPort" -ForegroundColor White
  Write-Host "  后端健康: http://127.0.0.1:$serverPort/health" -ForegroundColor White
  Write-Host "  运行日志: $LogDir" -ForegroundColor Gray
  Write-Host "  一键关闭: 双击 stop-vidmind.bat" -ForegroundColor Gray
  Write-Host "==============================================`n" -ForegroundColor Green

  if (-not $NoBrowser) {
    Start-Process "http://localhost:$frontPort" | Out-Null
  }
}

function Stop-VidMind {
  $serverPort = 19090
  $frontPort = 5173
  if (Test-Path -LiteralPath $EnvFile) {
    $envMap = Load-DotEnv $EnvFile
    if ($envMap['SERVER_PORT']) { $serverPort = [int]$envMap['SERVER_PORT'] }
  }

  Write-Step '[1/2] 停止后端与前端进程'
  if (Test-Path -LiteralPath $PidFile) {
    try {
      $saved = Get-Content -LiteralPath $PidFile -Raw | ConvertFrom-Json
      if ($saved.backendPid) { Stop-RecordedLauncher ([int]$saved.backendPid) $saved.backendStarted }
      if ($saved.frontendPid) { Stop-RecordedLauncher ([int]$saved.frontendPid) $saved.frontendStarted }
      if ($saved.serverPort) { $serverPort = [int]$saved.serverPort }
      if ($saved.frontPort) { $frontPort = [int]$saved.frontPort }
    } catch {
      Write-WarnLine "读取 PID 记录失败，改按端口清理"
    }
    Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
  }

  foreach ($port in @($serverPort, $frontPort)) {
    foreach ($p in (Get-ListeningPids $port)) {
      $owner = Get-CimInstance Win32_Process -Filter "ProcessId=$p"
      if ($owner.Name -in 'java.exe','node.exe' -and $owner.CommandLine -like "*$RootDir*") {
        Stop-ProcessTree $p
      }
    }
  }
  Write-Ok "后端 ($serverPort) 与前端 ($frontPort) 已停止"

  Write-Step '[2/2] 安全关闭 Docker 中间件（保留全部数据）'
  $prevPref = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try {
    docker info 2>&1 | Out-Null
    if ($LASTEXITCODE -eq 0) {
      Push-Location $RootDir
      try {
        docker compose --env-file $EnvFile stop
        Write-Ok '所有 Docker 中间件容器已安全关闭'
      } finally {
        Pop-Location
      }
    } else {
      Write-Ok 'Docker 未运行，无需关闭容器'
    }
  } finally {
    $ErrorActionPreference = $prevPref
  }

  Write-Host "`nVidMind 已全部安全停止（本地视频与数据库数据均已保留）。`n" -ForegroundColor Green
}

function Show-Status {
  $serverPort = 19090
  if (Test-Path -LiteralPath $EnvFile) {
    $envMap = Load-DotEnv $EnvFile
    if ($envMap['SERVER_PORT']) { $serverPort = [int]$envMap['SERVER_PORT'] }
  }
  $bState = if (Test-PortListening $serverPort) { "RUNNING (:$serverPort)" } else { 'STOPPED' }
  $fState = if (Test-PortListening 5173) { 'RUNNING (:5173)' } else { 'STOPPED' }
  Write-Host "Backend : $bState"
  Write-Host "Frontend: $fState"
  $prevPref = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  docker info 2>&1 | Out-Null
  if ($LASTEXITCODE -eq 0) {
    Push-Location $RootDir
    try {
      docker compose --env-file $EnvFile --profile vector ps
    } finally {
      Pop-Location
    }
  } else {
    Write-Host 'Docker  : STOPPED'
  }
  $ErrorActionPreference = $prevPref
}

switch ($Action) {
  'start'  { Start-VidMind }
  'stop'   { Stop-VidMind }
  'status' { Show-Status }
}
