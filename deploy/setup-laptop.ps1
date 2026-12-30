<#
.SYNOPSIS
  SmartDoc 新设备 / 答辩笔记本一键环境体检、版本校验与自动安装更新脚本（Windows）。
.DESCRIPTION
  自动检查新设备是否满足 SmartDoc 演示部署条件：
    1. 硬件与系统基线（Windows 10/11 64 位、CPU、内存、磁盘、WSL 2）
    2. 核心运行依赖（Git、Docker Desktop / Compose、宿主机 Ollama 与本地模型）
    3. 可选源码开发工具链（-IncludeDevTools：JDK 17、Node.js LTS、Maven）
    4. docker-compose.yml 锁定的中间件镜像（MySQL 8.0、Redis Stack 7.2、RabbitMQ 3.8、MinIO、ClamAV）
    5. 项目配置与端口（.env 密钥强度、AI Key 提示、8088 端口占用与 Compose 语法）
  缺少或版本不合格的组件支持一键安装/升级（优先 winget，备选 choco 或官方安装包下载）。
.EXAMPLE
  .\deploy\setup-laptop.ps1                     # 交互式：先检查，有缺失则询问是否一键修复
  .\deploy\setup-laptop.ps1 -CheckOnly          # 只读体检，不做任何修改
  .\deploy\setup-laptop.ps1 -AutoFix            # 自动安装/升级缺失组件并初始化 .env
  .\deploy\setup-laptop.ps1 -AutoFix -StartAfterFix  # 一键安装修复完成后直接启动 SmartDoc
  .\deploy\setup-laptop.ps1 -IncludeDevTools -CheckOnly # 连同 JDK 17 / Node / Maven 一起体检
#>
[CmdletBinding()]
param(
    [switch]$CheckOnly,
    [switch]$AutoFix,
    [switch]$IncludeDevTools,
    [switch]$SkipOllama,
    [switch]$StartAfterFix,
    [string]$OllamaModel = 'qwen2.5:3b',
    [switch]$Help
)

$ErrorActionPreference = 'Continue'

if ($Help) {
    Write-Host '================================================================' -ForegroundColor Cyan
    Write-Host '  SmartDoc 新设备一键环境体检与自动安装脚本 (Windows)' -ForegroundColor Cyan
    Write-Host '================================================================' -ForegroundColor Cyan
    Write-Host '用法: .\deploy\setup-laptop.ps1 [参数]'
    Write-Host ''
    Write-Host '参数说明:'
    Write-Host '  -CheckOnly              只读检查并输出诊断表，不安装、不修改任何文件'
    Write-Host '  -AutoFix                自动安装/升级缺失或版本不合要求的组件并修复 .env'
    Write-Host '  -IncludeDevTools        同时检查/安装源码开发工具链 (JDK 17, Node.js LTS, Maven)'
    Write-Host '  -SkipOllama             跳过宿主机 Ollama 与本地模型检查'
    Write-Host '  -OllamaModel <tag>      指定要检查/拉取的 Ollama 模型 (默认: qwen2.5:3b)'
    Write-Host '  -StartAfterFix          修复检查完成后自动执行 .\deploy\quickstart.ps1 启动服务'
    Write-Host '  -Help                   显示本帮助信息'
    Write-Host ''
    Write-Host '常用示例:'
    Write-Host '  .\deploy\setup-laptop.ps1                        # 先体检，发现问题可一键修复'
    Write-Host '  .\deploy\setup-laptop.ps1 -AutoFix -StartAfterFix # 新笔记本全自动装环境并启动'
    Write-Host '  .\deploy\setup-laptop.ps1 -CheckOnly             # 答辩前快速只读体检'
    exit 0
}

$RepoRoot = Split-Path -Parent $PSScriptRoot
Set-Location -LiteralPath $RepoRoot

$script:PassCount = 0
$script:WarnCount = 0
$script:FailCount = 0
$script:SummaryRows = New-Object System.Collections.Generic.List[object]
$script:FixActions = New-Object System.Collections.Generic.List[object]

$script:MinGitVersion = [version]'2.30.0'
$script:MinDockerVersion = [version]'24.0.0'
$script:MinComposeVersion = [version]'2.20.0'
$script:MinOllamaVersion = [version]'0.3.0'
$script:MinNodeVersion = [version]'18.18.0'
$script:RecNodeVersion = [version]'20.0.0'
$script:MinNpmVersion = [version]'9.0.0'
$script:MinMavenVersion = [version]'3.9.0'
$script:OllamaUrl = 'http://127.0.0.1:11434'

function Add-CheckResult {
    param(
        [string]$Component,
        [string]$Status,      # PASS / WARN / FAIL
        [string]$CurrentState,
        [string]$CurrentVer = '-',
        [string]$RequiredVer = '-',
        [string]$Note = ''
    )
    switch ($Status) {
        'PASS' { $script:PassCount++; $color = 'Green' }
        'WARN' { $script:WarnCount++; $color = 'Yellow' }
        default { $script:FailCount++; $color = 'Red' }
    }
    $script:SummaryRows.Add([PSCustomObject]@{
        Component = $Component
        State     = $CurrentState
        Current   = $CurrentVer
        Required  = $RequiredVer
        Result    = $Status
        Note      = $Note
    }) | Out-Null
    $suffix = if ([string]::IsNullOrWhiteSpace($Note)) { '' } else { " | $Note" }
    Write-Host ("[{0}] {1}: {2} (当前: {3}, 要求: {4}){5}" -f $Status, $Component, $CurrentState, $CurrentVer, $RequiredVer, $suffix) -ForegroundColor $color
}

function Add-FixAction {
    param(
        [string]$Id,
        [string]$Label,
        [bool]$IsRequired,
        [scriptblock]$Action
    )
    if ($script:FixActions | Where-Object { $_.Id -eq $Id }) { return }
    $script:FixActions.Add([PSCustomObject]@{
        Id         = $Id
        Label      = $Label
        IsRequired = $IsRequired
        Action     = $Action
    }) | Out-Null
}

function Parse-SemVer {
    param([string]$Text)
    if ([string]::IsNullOrWhiteSpace($Text)) { return $null }
    if ($Text -match '(\d+)\.(\d+)(?:\.(\d+))?') {
        $major = [int]$matches[1]
        $minor = [int]$matches[2]
        $patch = if ($matches[3]) { [int]$matches[3] } else { 0 }
        return [version]"$major.$minor.$patch"
    }
    return $null
}

function Test-IsAdmin {
    try {
        $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
        $principal = New-Object Security.Principal.WindowsPrincipal($identity)
        return $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    } catch {
        return $false
    }
}

function Update-SessionPath {
    try {
        $machinePath = [Environment]::GetEnvironmentVariable('Path', 'Machine')
        $userPath = [Environment]::GetEnvironmentVariable('Path', 'User')
        $extras = @(
            'C:\Program Files\Git\cmd',
            'D:\Git\Git\bin',
            'C:\Program Files\Docker\Docker\resources\bin',
            'C:\Program Files\nodejs',
            'D:\Node.js',
            (Join-Path $env:LOCALAPPDATA 'Programs\Ollama')
        ) | Where-Object { $_ -and (Test-Path -LiteralPath $_) }
        $parts = @()
        foreach ($p in (($machinePath + ';' + $userPath) -split ';') + $extras) {
            $trimmed = $p.Trim()
            if ($trimmed -and -not ($parts -contains $trimmed)) {
                $parts += $trimmed
            }
        }
        $env:Path = ($parts -join ';')
    } catch { }
}

function Find-Executable {
    param(
        [string]$Name,
        [string[]]$FallbackPaths = @()
    )
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($cmd) { return $cmd.Source }
    foreach ($fp in $FallbackPaths) {
        if ($fp -and (Test-Path -LiteralPath $fp)) { return $fp }
    }
    return $null
}

function Install-OrUpgradePackage {
    param(
        [string]$DisplayName,
        [string]$WingetId,
        [string]$ChocoId = '',
        [string]$InstallerUrl = '',
        [string]$InstallerArgs = '',
        [switch]$Upgrade
    )
    $modeLabel = if ($Upgrade) { '升级' } else { '安装' }
    Write-Host ">>> 正在$modeLabel $DisplayName ..." -ForegroundColor Cyan

    if (Get-Command winget -ErrorAction SilentlyContinue) {
        $verb = if ($Upgrade) { 'upgrade' } else { 'install' }
        $args = @($verb, '--id', $WingetId, '--exact', '--accept-package-agreements', '--accept-source-agreements', '--silent')
        & winget @args
        if ($LASTEXITCODE -eq 0) {
            Update-SessionPath
            Write-Host "    [OK] $DisplayName 通过 winget ${modeLabel}完成。" -ForegroundColor Green
            return $true
        }
        if ($Upgrade) {
            # 若 winget upgrade 提示非 winget 来源或未安装，回退尝试 install
            & winget install --id $WingetId --exact --accept-package-agreements --accept-source-agreements --silent
            if ($LASTEXITCODE -eq 0) {
                Update-SessionPath
                Write-Host "    [OK] $DisplayName 已通过 winget 安装/更新。" -ForegroundColor Green
                return $true
            }
        }
        Write-Host "    [WARN] winget ${modeLabel}未成功（退出码 $LASTEXITCODE），尝试备选方式..." -ForegroundColor Yellow
    }

    if ($ChocoId -and (Get-Command choco -ErrorAction SilentlyContinue)) {
        $verb = if ($Upgrade) { 'upgrade' } else { 'install' }
        & choco $verb $ChocoId -y
        if ($LASTEXITCODE -eq 0) {
            Update-SessionPath
            Write-Host "    [OK] $DisplayName 通过 Chocolatey ${modeLabel}完成。" -ForegroundColor Green
            return $true
        }
    }

    if ($InstallerUrl) {
        try {
            $fileName = [System.IO.Path]::GetFileName(($InstallerUrl -split '\?')[0])
            if (-not $fileName -or -not $fileName.EndsWith('.exe')) { $fileName = "$WingetId-installer.exe" }
            $dest = Join-Path $env:TEMP $fileName
            Write-Host "    正在从官方源下载安装包: $InstallerUrl" -ForegroundColor Cyan
            Invoke-WebRequest -Uri $InstallerUrl -OutFile $dest -UseBasicParsing
            if ($InstallerArgs) {
                Start-Process -FilePath $dest -ArgumentList $InstallerArgs -Wait
            } else {
                Start-Process -FilePath $dest -Wait
            }
            Update-SessionPath
            Write-Host "    [OK] 已运行 $DisplayName 官方安装程序。" -ForegroundColor Green
            return $true
        } catch {
            Write-Host "    [ERR] 下载或启动官方安装包失败: $($_.Exception.Message)" -ForegroundColor Red
            Write-Host "    请手动下载安装: $InstallerUrl" -ForegroundColor Yellow
        }
    } else {
        Write-Host "    [ERR] 未找到可用的包管理器 (winget/choco)，请手动安装 $DisplayName ($WingetId)。" -ForegroundColor Red
    }
    return $false
}

function Read-EnvMap {
    param([string]$Path)
    $map = @{}
    if (-not (Test-Path -LiteralPath $Path)) { return $map }
    foreach ($line in (Get-Content -LiteralPath $Path -Encoding UTF8)) {
        if ($line -match '^\s*([^#=]+?)=(.*)$') {
            $map[$matches[1].Trim()] = $matches[2].Trim()
        }
    }
    return $map
}

function Test-IsPlaceholderSecret {
    param([string]$Value, [int]$MinLen = 16)
    if ([string]::IsNullOrWhiteSpace($Value)) { return $true }
    if ($Value -match '(?i)replace-with-|change-me|changeme|example\.com') { return $true }
    if ($Value.Length -lt $MinLen) { return $true }
    return $false
}

function Test-IsWeakButActiveSecret {
    param([string]$Value, [int]$MinLen = 16)
    if ([string]::IsNullOrWhiteSpace($Value)) { return $false }
    if ($Value -match '(?i)replace-with-|change-me|changeme|example\.com') { return $false }
    return ($Value.Length -lt $MinLen -or $Value -match '123456')
}

function New-RandomSecret {
    $bytes = New-Object byte[] 32
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    return [Convert]::ToBase64String($bytes)
}

function Set-EnvValueInFile {
    param([string]$Path, [string]$Key, [string]$Value, [bool]$Force = $false)
    $lines = if (Test-Path -LiteralPath $Path) { @(Get-Content -LiteralPath $Path -Encoding UTF8) } else { @() }
    $pattern = "^$([regex]::Escape($Key))="
    $idx = -1
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match $pattern) { $idx = $i; break }
    }
    if ($idx -ge 0) {
        $curr = $lines[$idx].Substring($Key.Length + 1)
        $isPlaceholder = [string]::IsNullOrWhiteSpace($curr) -or ($curr -match '(?i)replace-with-|change-me|changeme|example\.com')
        if (-not $Force -and -not $isPlaceholder) { return $false }
        $lines[$idx] = "$Key=$Value"
    } else {
        $lines += "$Key=$Value"
    }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($Path, $lines, $utf8NoBom)
    return $true
}

function Initialize-SmartDocEnv {
    $envPath = Join-Path $RepoRoot '.env'
    $examplePath = Join-Path $RepoRoot '.env.example'
    $created = $false
    if (-not (Test-Path -LiteralPath $envPath)) {
        if (-not (Test-Path -LiteralPath $examplePath)) {
            Write-Host '    [ERR] 未找到 .env.example 模板文件。' -ForegroundColor Red
            return $false
        }
        Copy-Item -LiteralPath $examplePath -Destination $envPath
        $created = $true
        Write-Host '    [OK] 已从 .env.example 创建 .env' -ForegroundColor Green
    }

    $map = Read-EnvMap $envPath
    $mysqlPwd = if (Test-IsPlaceholderSecret $map['MYSQL_PASSWORD']) { New-RandomSecret } else { $map['MYSQL_PASSWORD'] }
    $rootPwd = if (Test-IsPlaceholderSecret $map['MYSQL_ROOT_PASSWORD']) { New-RandomSecret } else { $map['MYSQL_ROOT_PASSWORD'] }
    $mqPwd = if (Test-IsPlaceholderSecret $map['RABBITMQ_PASSWORD']) { New-RandomSecret } else { $map['RABBITMQ_PASSWORD'] }
    $minioPwd = if (Test-IsPlaceholderSecret $map['MINIO_SECRET_KEY']) { New-RandomSecret } else { $map['MINIO_SECRET_KEY'] }
    $webPort = if ([string]::IsNullOrWhiteSpace($map['SMARTDOC_WEB_PORT'])) { '8088' } else { $map['SMARTDOC_WEB_PORT'] }

    $changed = 0
    if ($created) {
        $defaults = @{
            'SMARTDOC_WEB_PORT'                 = $webPort
            'MYSQL_HOST'                        = 'mysql'
            'MYSQL_USERNAME'                    = 'smartdoc'
            'REDIS_HOST'                        = 'redis'
            'RABBITMQ_HOST'                     = 'rabbitmq'
            'RABBITMQ_USERNAME'                 = 'smartdoc'
            'RABBITMQ_DEFAULT_USER'             = 'smartdoc'
            'MINIO_ENDPOINT'                    = 'http://minio:9000'
            'MINIO_ACCESS_KEY'                  = 'smartdoc'
            'MINIO_ROOT_USER'                   = 'smartdoc'
            'JWT_ACTIVE_KID'                    = 'current'
            'SMARTDOC_BOOTSTRAP_ADMIN_USERNAME' = 'admin'
            'SMARTDOC_BOOTSTRAP_ADMIN_EMAIL'    = 'admin@example.com'
            'SMARTDOC_BOOTSTRAP_ADMIN_PHONE'    = '13800000000'
        }
        foreach ($kv in $defaults.GetEnumerator()) {
            if (Set-EnvValueInFile -Path $envPath -Key $kv.Key -Value $kv.Value -Force $true) { $changed++ }
        }
    }

    $secretTargets = @{
        'MYSQL_PASSWORD'                    = $mysqlPwd
        'MYSQL_ROOT_PASSWORD'               = $rootPwd
        'RABBITMQ_PASSWORD'                 = $mqPwd
        'RABBITMQ_DEFAULT_PASS'             = $mqPwd
        'MINIO_SECRET_KEY'                  = $minioPwd
        'MINIO_ROOT_PASSWORD'               = $minioPwd
        'JWT_KEYS'                          = "current:$(New-RandomSecret)"
        'INTERNAL_SERVICE_TOKEN'            = (New-RandomSecret)
        'SMARTDOC_AI_CREDENTIAL_MASTER_KEY' = (New-RandomSecret)
    }
    foreach ($kv in $secretTargets.GetEnumerator()) {
        if (Set-EnvValueInFile -Path $envPath -Key $kv.Key -Value $kv.Value -Force $false) { $changed++ }
    }

    if (Test-IsPlaceholderSecret $map['SMARTDOC_BOOTSTRAP_ADMIN_PASSWORD']) {
        $adminPwd = New-RandomSecret
        Set-EnvValueInFile -Path $envPath -Key 'SMARTDOC_BOOTSTRAP_ADMIN_PASSWORD' -Value $adminPwd -Force $true | Out-Null
        $changed++
        Write-Host '    [提示] 已生成随机管理员初始密码并写入 .env (键名 SMARTDOC_BOOTSTRAP_ADMIN_PASSWORD)，请妥善保存。' -ForegroundColor Yellow
    }

    $origin = "http://localhost:$webPort"
    $cors = $map['CORS_ALLOWED_ORIGINS']
    if ([string]::IsNullOrWhiteSpace($cors)) {
        Set-EnvValueInFile -Path $envPath -Key 'CORS_ALLOWED_ORIGINS' -Value $origin -Force $true | Out-Null
        $changed++
    } elseif (-not (($cors -split ',') | ForEach-Object { $_.Trim() } | Where-Object { $_ -eq $origin })) {
        Set-EnvValueInFile -Path $envPath -Key 'CORS_ALLOWED_ORIGINS' -Value "$cors,$origin" -Force $true | Out-Null
        $changed++
    }

    Write-Host "    [OK] .env 密钥与基础配置校验修复完成（更新 $changed 项，未覆盖任何已有有效值）。" -ForegroundColor Green
    return $true
}

function Invoke-PreflightAudit {
    param([bool]$RegisterFixes = $true)
    $script:PassCount = 0
    $script:WarnCount = 0
    $script:FailCount = 0
    $script:SummaryRows.Clear()
    $script:FixActions.Clear()

    Update-SessionPath

    Write-Host ''
    Write-Host '================================================================' -ForegroundColor Cyan
    Write-Host '  SmartDoc 新设备 / 答辩笔记本 环境体检报告' -ForegroundColor Cyan
    Write-Host "  仓库路径: $RepoRoot" -ForegroundColor DarkGray
    Write-Host "  检测模式: $(if ($CheckOnly) { '只读体检 (-CheckOnly)' } elseif ($AutoFix) { '自动修复 (-AutoFix)' } else { '交互式检查' })" -ForegroundColor DarkGray
    Write-Host '================================================================' -ForegroundColor Cyan

    # ── 1. 硬件与操作系统基线 ──
    Write-Host "`n[1/5] 硬件与系统基线" -ForegroundColor White
    try {
        $os = Get-CimInstance Win32_OperatingSystem -ErrorAction Stop
        $is64 = [Environment]::Is64BitOperatingSystem
        $build = [int]$os.BuildNumber
        if ($is64 -and $build -ge 19041) {
            Add-CheckResult '操作系统' 'PASS' '满足要求' "$($os.Caption) ($build)" 'Win10 2004+ / Win11 64位'
        } else {
            Add-CheckResult '操作系统' 'WARN' '版本偏旧或非64位' "$($os.Caption) ($build)" 'Win10 2004+ / Win11 64位' '建议升级系统以确保 WSL 2 与 Docker 稳定'
        }
    } catch {
        Add-CheckResult '操作系统' 'WARN' '无法读取信息' '-' 'Win10/11 64位'
    }

    try {
        $cpu = (Get-CimInstance Win32_Processor -ErrorAction Stop | Measure-Object -Property NumberOfLogicalProcessors -Sum).Sum
        if ($cpu -ge 4) {
            Add-CheckResult 'CPU 逻辑核心' 'PASS' '满足要求' "${cpu} 核" '>= 4 核'
        } else {
            Add-CheckResult 'CPU 逻辑核心' 'WARN' '性能偏紧' "${cpu} 核" '>= 4 核' '首次启动或本地推理会较慢'
        }
    } catch {
        Add-CheckResult 'CPU 逻辑核心' 'WARN' '无法读取' '-' '>= 4 核'
    }

    try {
        $cs = Get-CimInstance Win32_ComputerSystem -ErrorAction Stop
        $ramGb = [math]::Round($cs.TotalPhysicalMemory / 1GB, 1)
        if ($ramGb -ge 15) {
            Add-CheckResult '物理内存' 'PASS' '充裕' "${ramGb} GB" '>= 8 GB (推荐 16 GB)'
        } elseif ($ramGb -ge 7.5) {
            Add-CheckResult '物理内存' 'WARN' '基本够用' "${ramGb} GB" '>= 8 GB (推荐 16 GB)' '建议关闭无关程序，Ollama 推荐 3B 模型'
        } else {
            Add-CheckResult '物理内存' 'FAIL' '内存不足' "${ramGb} GB" '>= 8 GB (推荐 16 GB)' '运行 6 微服务 + 中间件可能 OOM'
        }
    } catch {
        Add-CheckResult '物理内存' 'WARN' '无法读取' '-' '>= 8 GB'
    }

    try {
        $driveLetter = (Split-Path -Qualifier $RepoRoot).TrimEnd(':')
        $disk = Get-PSDrive -Name $driveLetter -ErrorAction Stop
        $freeGb = [math]::Round($disk.Free / 1GB, 1)
        if ($freeGb -ge 15) {
            Add-CheckResult "磁盘可用空间 (${driveLetter}:)" 'PASS' '充裕' "${freeGb} GB" '>= 15 GB'
        } elseif ($freeGb -ge 8) {
            Add-CheckResult "磁盘可用空间 (${driveLetter}:)" 'WARN' '偏紧' "${freeGb} GB" '>= 15 GB' 'Docker 镜像与模型约占 8~12 GB'
        } else {
            Add-CheckResult "磁盘可用空间 (${driveLetter}:)" 'FAIL' '空间不足' "${freeGb} GB" '>= 15 GB' '请先清理磁盘后再拉取镜像'
        }
    } catch {
        Add-CheckResult '磁盘可用空间' 'WARN' '无法读取' '-' '>= 15 GB'
    }

    # WSL 2 检查
    $wslExe = Find-Executable 'wsl' @("$env:SystemRoot\System32\wsl.exe")
    if (-not $wslExe) {
        Add-CheckResult 'WSL 2 子系统' 'FAIL' '未安装' '无' 'WSL 2' 'Docker Desktop Windows 后端依赖'
        if ($RegisterFixes) {
            Add-FixAction 'wsl-install' '安装并启用 WSL 2（需管理员权限，可能需重启电脑）' $true {
                if (-not (Test-IsAdmin)) {
                    Write-Host '    [WARN] 安装 WSL 2 需要管理员权限，请右键以管理员身份运行 PowerShell 后执行: wsl --install --no-distribution' -ForegroundColor Yellow
                    return $false
                }
                & wsl --install --no-distribution
                & wsl --set-default-version 2
                return ($LASTEXITCODE -eq 0)
            }
        }
    } else {
        $wslOut = (& $wslExe --status 2>&1 | Out-String)
        $wslClean = ($wslOut -replace "`0", '').Trim()
        if ($LASTEXITCODE -eq 0 -and $wslClean -match '(?i)(2|version:\s*2|默认版本.*2|Default Version:\s*2)') {
            Add-CheckResult 'WSL 2 子系统' 'PASS' '已就绪' 'WSL 2' 'WSL 2'
        } else {
            Add-CheckResult 'WSL 2 子系统' 'WARN' '需确认默认版本/更新' '未知/旧版' 'WSL 2' '可执行 wsl --set-default-version 2 && wsl --update'
            if ($RegisterFixes) {
                Add-FixAction 'wsl-update' '更新 WSL 内核并将默认版本设为 2' $false {
                    & wsl --set-default-version 2 2>$null
                    & wsl --update
                    return ($LASTEXITCODE -eq 0)
                }
            }
        }
    }

    # ── 2. 核心运行依赖 ──
    Write-Host "`n[2/5] 核心运行依赖（Docker 演示模式必需）" -ForegroundColor White

    # Git
    $gitExe = Find-Executable 'git' @('D:\Git\Git\bin\git.exe', 'C:\Program Files\Git\cmd\git.exe')
    if (-not $gitExe) {
        Add-CheckResult 'Git' 'FAIL' '未安装' '无' ">= $script:MinGitVersion" '用于拉取/更新项目代码'
        if ($RegisterFixes) {
            Add-FixAction 'git-install' '一键安装最新 Git for Windows' $true {
                Install-OrUpgradePackage -DisplayName 'Git' -WingetId 'Git.Git' -ChocoId 'git' -InstallerUrl 'https://git-scm.com/download/win'
            }
        }
    } else {
        $gitRaw = (& $gitExe --version 2>&1 | Out-String).Trim()
        $gitVer = Parse-SemVer $gitRaw
        if ($gitVer -and $gitVer -ge $script:MinGitVersion) {
            Add-CheckResult 'Git' 'PASS' '已安装且版本合适' "$gitVer" ">= $script:MinGitVersion"
        } else {
            Add-CheckResult 'Git' 'WARN' '版本偏低' $(if ($gitVer) { "$gitVer" } else { $gitRaw }) ">= $script:MinGitVersion" '建议升级'
            if ($RegisterFixes) {
                Add-FixAction 'git-upgrade' '一键升级 Git 至最新版本' $false {
                    Install-OrUpgradePackage -DisplayName 'Git' -WingetId 'Git.Git' -ChocoId 'git' -Upgrade
                }
            }
        }
    }

    # Docker & Compose
    $dockerExe = Find-Executable 'docker' @('C:\Program Files\Docker\Docker\resources\bin\docker.exe')
    $dockerDaemonReady = $false
    if (-not $dockerExe) {
        Add-CheckResult 'Docker Desktop' 'FAIL' '未安装' '无' ">= $script:MinDockerVersion" '核心容器运行环境'
        Add-CheckResult 'Docker Compose' 'FAIL' '未安装' '无' ">= $script:MinComposeVersion" '随 Docker Desktop 提供'
        if ($RegisterFixes) {
            Add-FixAction 'docker-install' '一键下载安装最新 Docker Desktop' $true {
                Install-OrUpgradePackage -DisplayName 'Docker Desktop' -WingetId 'Docker.DockerDesktop' -ChocoId 'docker-desktop' `
                    -InstallerUrl 'https://desktop.docker.com/win/main/amd64/Docker%20Desktop%20Installer.exe' -InstallerArgs 'install --quiet --accept-license'
            }
        }
    } else {
        $dRaw = (& $dockerExe --version 2>&1 | Out-String).Trim()
        $dVer = Parse-SemVer $dRaw
        if ($dVer -and $dVer -ge $script:MinDockerVersion) {
            Add-CheckResult 'Docker Engine' 'PASS' '已安装且版本合适' "$dVer" ">= $script:MinDockerVersion"
        } else {
            Add-CheckResult 'Docker Engine' 'FAIL' '版本过低' $(if ($dVer) { "$dVer" } else { $dRaw }) ">= $script:MinDockerVersion" '请升级 Docker Desktop'
            if ($RegisterFixes) {
                Add-FixAction 'docker-upgrade' '一键升级 Docker Desktop 至最新版本' $true {
                    Install-OrUpgradePackage -DisplayName 'Docker Desktop' -WingetId 'Docker.DockerDesktop' -ChocoId 'docker-desktop' -Upgrade
                }
            }
        }

        $cRaw = (& $dockerExe compose version 2>&1 | Out-String).Trim()
        $cVer = Parse-SemVer $cRaw
        if ($LASTEXITCODE -eq 0 -and $cVer -and $cVer -ge $script:MinComposeVersion) {
            Add-CheckResult 'Docker Compose' 'PASS' '已安装且版本合适' "$cVer" ">= $script:MinComposeVersion"
        } else {
            Add-CheckResult 'Docker Compose' 'FAIL' '缺失或版本过低' $(if ($cVer) { "$cVer" } else { '未就绪' }) ">= $script:MinComposeVersion" '随 Docker Desktop 升级'
            if ($RegisterFixes) {
                Add-FixAction 'docker-upgrade' '一键升级 Docker Desktop（含最新 Compose v2）' $true {
                    Install-OrUpgradePackage -DisplayName 'Docker Desktop' -WingetId 'Docker.DockerDesktop' -ChocoId 'docker-desktop' -Upgrade
                }
            }
        }

        & $dockerExe info *> $null
        if ($LASTEXITCODE -eq 0) {
            $dockerDaemonReady = $true
            Add-CheckResult 'Docker 守护进程' 'PASS' '运行中' 'Active' 'Active'
        } else {
            Add-CheckResult 'Docker 守护进程' 'FAIL' '未启动' 'Stopped' 'Active' '请启动 Docker Desktop'
            if ($RegisterFixes) {
                Add-FixAction 'docker-start' '尝试启动 Docker Desktop 并等待就绪（最多 60 秒）' $true {
                    $ddExe = 'C:\Program Files\Docker\Docker\Docker Desktop.exe'
                    if (-not (Test-Path -LiteralPath $ddExe)) {
                        Write-Host '    [ERR] 未找到 Docker Desktop.exe，请手动打开 Docker Desktop。' -ForegroundColor Red
                        return $false
                    }
                    Start-Process -FilePath $ddExe | Out-Null
                    for ($i = 0; $i -lt 30; $i++) {
                        Start-Sleep -Seconds 2
                        & $dockerExe info *> $null
                        if ($LASTEXITCODE -eq 0) {
                            Write-Host '    [OK] Docker Desktop 已就绪。' -ForegroundColor Green
                            return $true
                        }
                    }
                    Write-Host '    [WARN] 等待 Docker 启动超时，请确认桌面端是否弹出初始化向导。' -ForegroundColor Yellow
                    return $false
                }
            }
        }
    }

    # Ollama (Optional unless user relies on local routing)
    if ($SkipOllama) {
        Add-CheckResult 'Ollama 本地模型' 'WARN' '已跳过' '-' '>= 0.3.0' '传入了 -SkipOllama'
    } else {
        $ollamaExe = Find-Executable 'ollama' @((Join-Path $env:LOCALAPPDATA 'Programs\Ollama\ollama.exe'))
        if (-not $ollamaExe) {
            Add-CheckResult 'Ollama 引擎' 'WARN' '未安装' '无' ">= $script:MinOllamaVersion" '涉密库离线推理依赖（纯云端演示可跳过）'
            if ($RegisterFixes) {
                Add-FixAction 'ollama-install' "一键安装 Ollama 并拉取本地模型 $OllamaModel" $false {
                    $ok = Install-OrUpgradePackage -DisplayName 'Ollama' -WingetId 'Ollama.Ollama' `
                        -InstallerUrl 'https://ollama.com/download/OllamaSetup.exe'
                    if (-not $ok) { return $false }
                    $oExe = Find-Executable 'ollama' @((Join-Path $env:LOCALAPPDATA 'Programs\Ollama\ollama.exe'))
                    if ($oExe) {
                        Start-Process -FilePath $oExe -ArgumentList 'serve' -WindowStyle Hidden | Out-Null
                        Start-Sleep -Seconds 3
                        & $oExe pull $OllamaModel
                        return ($LASTEXITCODE -eq 0)
                    }
                    return $false
                }
            }
        } else {
            $oRaw = (& $ollamaExe --version 2>&1 | Out-String).Trim()
            $oVer = Parse-SemVer $oRaw
            if ($oVer -and $oVer -ge $script:MinOllamaVersion) {
                Add-CheckResult 'Ollama 引擎' 'PASS' '已安装且版本合适' "$oVer" ">= $script:MinOllamaVersion"
            } else {
                Add-CheckResult 'Ollama 引擎' 'WARN' '版本偏旧' $(if ($oVer) { "$oVer" } else { $oRaw }) ">= $script:MinOllamaVersion" '建议升级'
                if ($RegisterFixes) {
                    Add-FixAction 'ollama-upgrade' '一键升级 Ollama 至最新版本' $false {
                        Install-OrUpgradePackage -DisplayName 'Ollama' -WingetId 'Ollama.Ollama' -Upgrade
                    }
                }
            }

            try {
                $tags = Invoke-RestMethod -Uri "$script:OllamaUrl/api/tags" -TimeoutSec 3 -ErrorAction Stop
                $models = @($tags.models | ForEach-Object { $_.name })
                Add-CheckResult 'Ollama 服务' 'PASS' '运行中' "模型 $($models.Count) 个" 'Active'
                $prefix = ($OllamaModel -split ':')[0]
                if ($models | Where-Object { $_ -eq $OllamaModel -or $_ -like "$OllamaModel*" -or $_ -like "$prefix`:latest" }) {
                    Add-CheckResult "本地模型 $OllamaModel" 'PASS' '已拉取' $OllamaModel $OllamaModel
                } else {
                    Add-CheckResult "本地模型 $OllamaModel" 'WARN' '未拉取' '无' $OllamaModel '涉密库本地路由需先 pull'
                    if ($RegisterFixes) {
                        Add-FixAction 'ollama-pull' "拉取本地模型 $OllamaModel" $false {
                            & $ollamaExe pull $OllamaModel
                            return ($LASTEXITCODE -eq 0)
                        }
                    }
                }
            } catch {
                Add-CheckResult 'Ollama 服务' 'WARN' '未启动' 'Stopped' 'Active' '涉密库将 fail-closed 不回退云端'
                if ($RegisterFixes) {
                    Add-FixAction 'ollama-start' "启动 Ollama 服务并确保模型 $OllamaModel 就绪" $false {
                        Start-Process -FilePath $ollamaExe -ArgumentList 'serve' -WindowStyle Hidden | Out-Null
                        for ($i = 0; $i -lt 10; $i++) {
                            Start-Sleep -Seconds 1
                            try {
                                $tags = Invoke-RestMethod -Uri "$script:OllamaUrl/api/tags" -TimeoutSec 2 -ErrorAction Stop
                                $models = @($tags.models | ForEach-Object { $_.name })
                                if (-not ($models | Where-Object { $_ -like "$OllamaModel*" })) {
                                    & $ollamaExe pull $OllamaModel
                                }
                                return $true
                            } catch { }
                        }
                        return $false
                    }
                }
            }
        }
    }

    # ── 3. 可选源码开发工具链 ──
    Write-Host "`n[3/5] 源码开发工具链（仅 -IncludeDevTools 启用安装）" -ForegroundColor White
    if ($IncludeDevTools) {
        # JDK 17
        $javaExe = Find-Executable 'java'
        if (-not $javaExe) {
            Add-CheckResult 'JDK 17' 'FAIL' '未安装' '无' '17.x' '后端 Maven 构建与单测需要'
            if ($RegisterFixes) {
                Add-FixAction 'jdk-install' '一键安装 Eclipse Temurin JDK 17' $true {
                    Install-OrUpgradePackage -DisplayName 'Temurin JDK 17' -WingetId 'EclipseAdoptium.Temurin.17.JDK' -ChocoId 'temurin17'
                }
            }
        } else {
            $jRaw = (& $javaExe -version 2>&1 | Out-String)
            $jVer = Parse-SemVer $jRaw
            if ($jVer -and $jVer.Major -eq 17) {
                Add-CheckResult 'JDK 17' 'PASS' '版本匹配' "$jVer" '17.x'
            } elseif ($jVer -and $jVer.Major -gt 17) {
                Add-CheckResult 'JDK 17' 'WARN' '主版本非 17' "$jVer" '17.x' '项目 pom.xml 目标版本为 17，建议装 Temurin 17'
                if ($RegisterFixes) {
                    Add-FixAction 'jdk-install' '一键安装 Eclipse Temurin JDK 17' $false {
                        Install-OrUpgradePackage -DisplayName 'Temurin JDK 17' -WingetId 'EclipseAdoptium.Temurin.17.JDK' -ChocoId 'temurin17'
                    }
                }
            } else {
                Add-CheckResult 'JDK 17' 'FAIL' '版本过低' $(if ($jVer) { "$jVer" } else { '未知' }) '17.x'
                if ($RegisterFixes) {
                    Add-FixAction 'jdk-install' '一键安装 Eclipse Temurin JDK 17' $true {
                        Install-OrUpgradePackage -DisplayName 'Temurin JDK 17' -WingetId 'EclipseAdoptium.Temurin.17.JDK' -ChocoId 'temurin17'
                    }
                }
            }
        }

        # Node.js & npm
        $nodeExe = Find-Executable 'node' @('D:\Node.js\node.exe', 'C:\Program Files\nodejs\node.exe')
        if (-not $nodeExe) {
            Add-CheckResult 'Node.js' 'FAIL' '未安装' '无' '>= 18.18 (推荐 20 LTS)' '前端 Vite 构建与测试需要'
            if ($RegisterFixes) {
                Add-FixAction 'node-install' '一键安装 Node.js LTS (20/22)' $true {
                    Install-OrUpgradePackage -DisplayName 'Node.js LTS' -WingetId 'OpenJS.NodeJS.LTS' -ChocoId 'nodejs-lts'
                }
            }
        } else {
            $nRaw = (& $nodeExe -v 2>&1 | Out-String).Trim()
            $nVer = Parse-SemVer $nRaw
            if ($nVer -and $nVer -ge $script:RecNodeVersion) {
                Add-CheckResult 'Node.js' 'PASS' '已安装且版本合适' "$nVer" '>= 20 LTS'
            } elseif ($nVer -and $nVer -ge $script:MinNodeVersion) {
                Add-CheckResult 'Node.js' 'WARN' '满足最低要求但建议升级' "$nVer" '>= 20 LTS'
                if ($RegisterFixes) {
                    Add-FixAction 'node-upgrade' '升级 Node.js 至最新 LTS 版本' $false {
                        Install-OrUpgradePackage -DisplayName 'Node.js LTS' -WingetId 'OpenJS.NodeJS.LTS' -ChocoId 'nodejs-lts' -Upgrade
                    }
                }
            } else {
                Add-CheckResult 'Node.js' 'FAIL' '版本过低' $(if ($nVer) { "$nVer" } else { $nRaw }) '>= 18.18 (推荐 20 LTS)'
                if ($RegisterFixes) {
                    Add-FixAction 'node-upgrade' '一键升级 Node.js 至最新 LTS 版本' $true {
                        Install-OrUpgradePackage -DisplayName 'Node.js LTS' -WingetId 'OpenJS.NodeJS.LTS' -ChocoId 'nodejs-lts' -Upgrade
                    }
                }
            }
        }

        $npmExe = Find-Executable 'npm.cmd' @('D:\Node.js\npm.cmd', 'C:\Program Files\nodejs\npm.cmd')
        if ($npmExe) {
            $npmRaw = (& $npmExe -v 2>&1 | Out-String).Trim()
            $npmVer = Parse-SemVer $npmRaw
            if ($npmVer -and $npmVer -ge $script:MinNpmVersion) {
                Add-CheckResult 'npm' 'PASS' '已就绪' "$npmVer" ">= $script:MinNpmVersion"
            } else {
                Add-CheckResult 'npm' 'WARN' '版本偏低' $(if ($npmVer) { "$npmVer" } else { $npmRaw }) ">= $script:MinNpmVersion"
            }
        } else {
            Add-CheckResult 'npm' 'FAIL' '未找到' '无' ">= $script:MinNpmVersion" '随 Node.js 提供'
        }

        # Maven
        $mvnExe = Find-Executable 'mvn.cmd'
        if ($mvnExe) {
            $mRaw = (& $mvnExe -v 2>&1 | Out-String)
            $mVer = Parse-SemVer $mRaw
            if ($mVer -and $mVer -ge $script:MinMavenVersion) {
                Add-CheckResult 'Maven' 'PASS' '已安装且版本合适' "$mVer" ">= $script:MinMavenVersion"
            } else {
                Add-CheckResult 'Maven' 'WARN' '版本偏低' $(if ($mVer) { "$mVer" } else { '未知' }) ">= $script:MinMavenVersion"
                if ($RegisterFixes) {
                    Add-FixAction 'maven-upgrade' '升级 Apache Maven 至最新版本' $false {
                        Install-OrUpgradePackage -DisplayName 'Apache Maven' -WingetId 'Apache.Maven' -ChocoId 'maven' -Upgrade
                    }
                }
            }
        } elseif (Test-Path -LiteralPath (Join-Path $RepoRoot 'mvnw.cmd')) {
            Add-CheckResult 'Maven' 'PASS' '可使用项目内置 mvnw.cmd' 'Wrapper' ">= $script:MinMavenVersion"
        } else {
            Add-CheckResult 'Maven' 'WARN' '未安装' '无' ">= $script:MinMavenVersion" 'Docker 构建模式下非必需'
            if ($RegisterFixes) {
                Add-FixAction 'maven-install' '一键安装 Apache Maven' $false {
                    Install-OrUpgradePackage -DisplayName 'Apache Maven' -WingetId 'Apache.Maven' -ChocoId 'maven'
                }
            }
        }
    } else {
        Write-Host '  (Docker 演示模式无需宿主机安装 JDK/Node/Maven；如需本地开发请加 -IncludeDevTools)' -ForegroundColor DarkGray
    }

    # ── 4. Docker 中间件锁定镜像版本检查 ──
    Write-Host "`n[4/5] 项目中间件镜像版本（与 docker-compose.yml 对齐）" -ForegroundColor White
    $requiredImages = @(
        @{ Name = 'MySQL 数据库'; Image = 'mysql:8.0'; Required = $true },
        @{ Name = 'Redis Stack (HNSW)'; Image = 'redis/redis-stack-server:7.2.0-v20'; Required = $true },
        @{ Name = 'RabbitMQ 消息队列'; Image = 'rabbitmq:3.8-management'; Required = $true },
        @{ Name = 'MinIO 对象存储'; Image = 'minio/minio:RELEASE.2024-06-13T22-53-53Z'; Required = $true },
        @{ Name = 'ClamAV 病毒扫描'; Image = 'clamav/clamav:1.4'; Required = $false }
    )
    if (-not $dockerDaemonReady) {
        Add-CheckResult '中间件镜像检查' 'WARN' '暂跳过' '-' 'Docker 运行后检查' '等待 Docker 守护进程启动'
    } else {
        $localImages = @(& $dockerExe images --format '{{.Repository}}:{{.Tag}}' 2>$null)
        foreach ($item in $requiredImages) {
            $img = $item.Image
            if ($localImages -contains $img) {
                Add-CheckResult $item.Name 'PASS' '本地已缓存' $img $img
            } else {
                $status = if ($item.Required) { 'WARN' } else { 'WARN' }
                $tip = if ($item.Required) { '首次 docker compose up 会自动拉取，可提前预拉取避免现场断网' } else { '可选（启用病毒扫描时需要）' }
                Add-CheckResult $item.Name $status '本地未缓存' '缺失' $img $tip
                if ($RegisterFixes) {
                    $fixId = 'pull-' + ($img -replace '[^a-zA-Z0-9]', '-')
                    $capturedImg = $img
                    $capturedName = $item.Name
                    Add-FixAction $fixId "预拉取中间件镜像 $capturedName ($capturedImg)" $false ([scriptblock]::Create(@"
Write-Host '>>> 正在拉取镜像 $capturedImg ...' -ForegroundColor Cyan
docker pull '$capturedImg'
return (`$LASTEXITCODE -eq 0)
"@))
                }
            }
        }
    }

    # ── 5. 项目配置与端口检查 ──
    Write-Host "`n[5/5] 项目配置 (.env)、端口与编排校验" -ForegroundColor White
    $envPath = Join-Path $RepoRoot '.env'
    $envMap = Read-EnvMap $envPath
    $webPort = if ([string]::IsNullOrWhiteSpace($envMap['SMARTDOC_WEB_PORT'])) { 8088 } else { [int]$envMap['SMARTDOC_WEB_PORT'] }

    if (-not (Test-Path -LiteralPath $envPath)) {
        Add-CheckResult '.env 配置文件' 'FAIL' '缺失' '无' '必须存在' '可一键从 .env.example 生成并填充随机强密钥'
        if ($RegisterFixes) {
            Add-FixAction 'env-init' '从 .env.example 初始化 .env 并自动生成 32 位随机强密钥' $true {
                Initialize-SmartDocEnv
            }
        }
    } else {
        $placeholderKeys = @()
        $weakActiveKeys = @()
        foreach ($k in @('MYSQL_ROOT_PASSWORD', 'MYSQL_PASSWORD', 'RABBITMQ_PASSWORD', 'MINIO_SECRET_KEY', 'JWT_KEYS', 'INTERNAL_SERVICE_TOKEN', 'SMARTDOC_AI_CREDENTIAL_MASTER_KEY')) {
            $val = $envMap[$k]
            if ([string]::IsNullOrWhiteSpace($val) -or $val -match '(?i)replace-with-|change-me|changeme|example\.com') {
                $placeholderKeys += $k
            } elseif (Test-IsWeakButActiveSecret $val) {
                $weakActiveKeys += $k
            }
        }
        if ($placeholderKeys.Count -gt 0) {
            Add-CheckResult '.env 关键密钥' 'FAIL' "缺失/占位($($placeholderKeys.Count)项)" ($placeholderKeys -join ',') '>= 16位随机字符' '可一键补全随机强密钥（不覆盖已有有效值）'
            if ($RegisterFixes) {
                Add-FixAction 'env-init' '为 .env 中缺失/占位的密钥一键生成强随机值' $true {
                    Initialize-SmartDocEnv
                }
            }
        } elseif ($weakActiveKeys.Count -gt 0) {
            Add-CheckResult '.env 关键密钥' 'WARN' "偏弱($($weakActiveKeys.Count)项)" ($weakActiveKeys -join ',') '>= 16位随机字符' '已有数据卷运行中，为避免失联不自动轮换；新设备部署建议使用强随机密钥'
        } else {
            Add-CheckResult '.env 关键密钥' 'PASS' '全部达标' '7/7 已配置' '>= 16位随机字符'
        }

        $hasCloud = (-not [string]::IsNullOrWhiteSpace($envMap['OPENAI_API_KEY'])) -or (-not [string]::IsNullOrWhiteSpace($envMap['DASHSCOPE_API_KEY']))
        if ($hasCloud) {
            Add-CheckResult '云端 AI API Key' 'PASS' '已配置' '已设置' '云端 LLM / Embedding'
        } else {
            Add-CheckResult '云端 AI API Key' 'WARN' '未配置' '空' 'OPENAI_API_KEY / DASHSCOPE_API_KEY' '如需云端问答或向量化，请部署后在 .env 填写（纯本地 Ollama 可忽略）'
        }
    }

    # 端口占用检查
    $portList = @(@{ Port = $webPort; Label = "Web 演示端口 ($webPort)" })
    if ($IncludeDevTools) {
        $portList += @{ Port = 8080; Label = '开发网关端口 (8080)' }
        $portList += @{ Port = 5173; Label = 'Vite 前端端口 (5173)' }
    }
    $smartdocWebRunning = $false
    if ($dockerDaemonReady) {
        $runningNames = @(& $dockerExe ps --format '{{.Names}}' 2>$null)
        if ($runningNames -contains 'smartdoc-web') { $smartdocWebRunning = $true }
    }
    foreach ($pt in $portList) {
        $listener = Get-NetTCPConnection -LocalPort $pt.Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
        if (-not $listener) {
            Add-CheckResult $pt.Label 'PASS' '空闲可用' "$($pt.Port)" '未被冲突占用'
        } elseif ($pt.Port -eq $webPort -and $smartdocWebRunning) {
            Add-CheckResult $pt.Label 'PASS' 'SmartDoc 已在运行' "PID $($listener.OwningProcess)" 'SmartDoc / 空闲' "访问 http://localhost:$webPort"
        } else {
            $procName = try { (Get-Process -Id $listener.OwningProcess -ErrorAction Stop).ProcessName } catch { 'unknown' }
            Add-CheckResult $pt.Label 'WARN' "被 $procName 占用" "PID $($listener.OwningProcess)" '空闲' "请关闭 $procName 或在 .env 中修改 SMARTDOC_WEB_PORT"
        }
    }

    # Compose 语法校验
    if ($dockerExe -and (Test-Path -LiteralPath $envPath)) {
        & $dockerExe compose --env-file .env -f docker-compose.yml -f docker-compose.quickstart.yml config --quiet *> $null
        if ($LASTEXITCODE -eq 0) {
            Add-CheckResult 'Compose 编排校验' 'PASS' '语法正确' 'Valid' 'Valid'
        } else {
            Add-CheckResult 'Compose 编排校验' 'FAIL' '校验失败' 'Invalid' 'Valid' '请检查 .env 与 docker-compose.yml'
        }
    }
}

function Show-SummaryTable {
    Write-Host ''
    Write-Host '========================= 体检汇总表 =========================' -ForegroundColor Cyan
    $script:SummaryRows | Format-Table -AutoSize -Property @(
        @{ Label = '检查项'; Expression = { $_.Component } },
        @{ Label = '状态'; Expression = { $_.State } },
        @{ Label = '当前版本/值'; Expression = { $_.Current } },
        @{ Label = '要求版本/值'; Expression = { $_.Required } },
        @{ Label = '结论'; Expression = { $_.Result } }
    ) | Out-Host
    Write-Host ("汇总: PASS={0}  WARN={1}  FAIL={2}  可自动修复项={3}" -f $script:PassCount, $script:WarnCount, $script:FailCount, $script:FixActions.Count) -ForegroundColor White
    Write-Host '==============================================================' -ForegroundColor Cyan
}

# ── 主流程 ──
Invoke-PreflightAudit -RegisterFixes $true
Show-SummaryTable

$shouldFix = $false
if ($script:FixActions.Count -gt 0 -and -not $CheckOnly) {
    if ($AutoFix) {
        $shouldFix = $true
    } else {
        Write-Host "`n检测到以下可自动安装 / 升级 / 配置的项目：" -ForegroundColor Yellow
        $idx = 1
        foreach ($fx in $script:FixActions) {
            $tag = if ($fx.IsRequired) { '[必需]' } else { '[推荐]' }
            Write-Host "  $idx. $tag $($fx.Label)"
            $idx++
        }
        $ans = Read-Host "`n是否立即执行以上自动安装/更新/配置修复? [Y/N]"
        if ($ans -match '^(?i)y(es)?$') { $shouldFix = $true }
    }
}

if ($shouldFix) {
    Write-Host "`n==================== 开始执行一键修复 ====================" -ForegroundColor Cyan
    foreach ($fx in $script:FixActions) {
        try {
            $null = & $fx.Action
        } catch {
            Write-Host "    [ERR] 执行 '$($fx.Label)' 出错: $($_.Exception.Message)" -ForegroundColor Red
        }
    }
    Write-Host "`n==================== 修复后复检 ==========================" -ForegroundColor Cyan
    Invoke-PreflightAudit -RegisterFixes $false
    Show-SummaryTable
}

if ($script:FailCount -eq 0 -and $StartAfterFix -and -not $CheckOnly) {
    Write-Host "`n所有必需环境已就绪，正在启动 SmartDoc (.\deploy\quickstart.ps1)..." -ForegroundColor Green
    & (Join-Path $PSScriptRoot 'quickstart.ps1')
    exit $LASTEXITCODE
}

if ($script:FailCount -gt 0) {
    Write-Host "`n[提示] 仍有 $($script:FailCount) 项必需条件未满足。请执行:" -ForegroundColor Red
    Write-Host '       .\deploy\setup-laptop.ps1 -AutoFix' -ForegroundColor Yellow
    Write-Host '       （若刚安装完 WSL 2 或 Docker Desktop，请先重启电脑后再重跑本脚本）' -ForegroundColor Yellow
    exit 1
} else {
    Write-Host "`n[就绪] 当前设备已满足 SmartDoc 演示部署条件！" -ForegroundColor Green
    Write-Host '       一键启动命令: .\deploy\quickstart.ps1' -ForegroundColor Cyan
    Write-Host '       体检 + 自动启动: .\deploy\setup-laptop.ps1 -AutoFix -StartAfterFix' -ForegroundColor Cyan
    exit 0
}
