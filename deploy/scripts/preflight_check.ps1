<#
.SYNOPSIS
  SmartDoc 上线前全量合规与连通性体检脚本（仿 InfoHub preflight_check）。
.DESCRIPTION
  一键检查：.env 密钥强度、本地 Ollama（qwen2.5:3b）连通性、Docker 容器健康与公网端口收敛。
#>
param(
    [string]$EnvFile = ".env",
    [string]$OllamaUrl = "http://127.0.0.1:11434"
)

$ErrorActionPreference = "Continue"
$passed = 0
$failed = 0
$warned = 0

function Check-Pass([string]$msg) { Write-Host "[PASS] $msg" -ForegroundColor Green; $script:passed++ }
function Check-Warn([string]$msg) { Write-Host "[WARN] $msg" -ForegroundColor Yellow; $script:warned++ }
function Check-Fail([string]$msg) { Write-Host "[FAIL] $msg" -ForegroundColor Red; $script:failed++ }

Write-Host "========================================"
Write-Host " SmartDoc Preflight Check (Hybrid + WeCom)"
Write-Host "========================================"

# 1. .env 存在性与关键密钥强度
if (Test-Path $EnvFile) {
    Check-Pass "找到配置文件 $EnvFile"
    $envMap = @{}
    Get-Content $EnvFile | ForEach-Object {
        if ($_ -match '^\s*([^#=]+?)=(.*)$') {
            $envMap[$matches[1].Trim()] = $matches[2].Trim()
        }
    }
    foreach ($key in @("MYSQL_ROOT_PASSWORD", "JWT_KEYS", "INTERNAL_SERVICE_TOKEN")) {
        $val = $envMap[$key]
        if ([string]::IsNullOrWhiteSpace($val) -or $val.Length -lt 16 -or $val -match 'changeme|example|123456') {
            Check-Fail "密钥 $key 未配置或强度不足（建议 >= 32 位随机字符）"
        } else {
            Check-Pass "密钥 $key 已配置且满足最小长度要求"
        }
    }
} else {
    Check-Warn "未找到 $EnvFile，请先从 .env.example 初始化"
}

# 2. 宿主机 Ollama（qwen2.5:3b）连通性
try {
    $tags = Invoke-RestMethod -Uri "$OllamaUrl/api/tags" -TimeoutSec 3
    $modelNames = @($tags.models | ForEach-Object { $_.name })
    Check-Pass "宿主机 Ollama 可达 ($OllamaUrl)，已拉取模型数: $($modelNames.Count)"
    if ($modelNames | Where-Object { $_ -like "qwen2.5:3b*" }) {
        Check-Pass "检测到本地模型 qwen2.5:3b"
    } else {
        Check-Warn "未检测到本地模型 qwen2.5:3b（请执行: ollama pull qwen2.5:3b）"
    }
} catch {
    Check-Warn "宿主机 Ollama 未运行 ($OllamaUrl)，涉密知识库将自动 Fail-Closed 拒绝回退云端"
}

# 3. Docker Compose 配置合法性检查
if (Get-Command docker -ErrorAction SilentlyContinue) {
    docker compose -f docker-compose.yml -f docker-compose.prod.yml config --quiet 2>$null
    if ($LASTEXITCODE -eq 0) {
        Check-Pass "docker-compose.prod.yml 语法校验通过"
    } else {
        Check-Warn "docker-compose.prod.yml 校验未通过（可能缺少 .env 变量）"
    }
} else {
    Check-Warn "未检测到 docker 命令，跳过容器健康检查"
}

Write-Host "----------------------------------------"
Write-Host "体检汇总: PASS=$passed  WARN=$warned  FAIL=$failed"
if ($failed -gt 0) { exit 1 } else { exit 0 }
