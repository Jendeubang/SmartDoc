#!/usr/bin/env bash
set -uo pipefail

# SmartDoc 新设备 / 答辩笔记本一键环境体检与自动安装脚本 (macOS / Linux)
# 用法:
#   ./deploy/setup-laptop.sh                        # 交互式检查并询问是否修复
#   ./deploy/setup-laptop.sh --check-only           # 只读体检
#   ./deploy/setup-laptop.sh --auto-fix --start     # 自动安装修复并启动 SmartDoc

CHECK_ONLY=0
AUTO_FIX=0
INCLUDE_DEV=0
SKIP_OLLAMA=0
START_AFTER=0
OLLAMA_MODEL="qwen2.5:3b"
OLLAMA_URL="http://127.0.0.1:11434"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --check-only) CHECK_ONLY=1; shift ;;
    --auto-fix) AUTO_FIX=1; shift ;;
    --include-dev) INCLUDE_DEV=1; shift ;;
    --skip-ollama) SKIP_OLLAMA=1; shift ;;
    --start) START_AFTER=1; shift ;;
    --ollama-model) OLLAMA_MODEL="${2:-qwen2.5:3b}"; shift 2 ;;
    -h|--help)
      cat <<'EOF'
SmartDoc 新设备一键环境体检与自动安装脚本 (macOS / Linux)
用法: ./deploy/setup-laptop.sh [选项]

选项:
  --check-only            只读体检，不做任何修改
  --auto-fix              自动安装/升级缺失或版本不合要求的组件并修复 .env
  --include-dev           同时检查/安装源码开发工具链 (JDK 17, Node.js LTS, Maven)
  --skip-ollama           跳过宿主机 Ollama 与本地模型检查
  --ollama-model <tag>    指定 Ollama 本地模型 (默认: qwen2.5:3b)
  --start                 体检修复通过后自动运行 ./deploy/quickstart.sh
  -h, --help              显示本帮助信息
EOF
      exit 0
      ;;
    *) echo "未知参数: $1 (使用 --help 查看帮助)" >&2; exit 2 ;;
  esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$REPO_ROOT" || exit 1

PASS=0; WARN=0; FAIL=0
FIX_IDS=()
FIX_LABELS=()

OS_TYPE="$(uname -s)"
log_pass() { printf '\033[32m[PASS]\033[0m %s\n' "$1"; PASS=$((PASS+1)); }
log_warn() { printf '\033[33m[WARN]\033[0m %s\n' "$1"; WARN=$((WARN+1)); }
log_fail() { printf '\033[31m[FAIL]\033[0m %s\n' "$1"; FAIL=$((FAIL+1)); }

queue_fix() {
  local id="$1" label="$2"
  for existing in "${FIX_IDS[@]:-}"; do
    [[ "$existing" == "$id" ]] && return 0
  done
  FIX_IDS+=("$id")
  FIX_LABELS+=("$label")
}

ver_ge() {
  local a="${1#v}" b="${2#v}"
  [[ "$(printf '%s\n%s\n' "$b" "$a" | sort -V | head -n1)" == "$b" ]]
}

extract_ver() {
  echo "$1" | grep -oE '[0-9]+\.[0-9]+(\.[0-9]+)?' | head -n1
}

rand_secret() {
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -base64 32 | tr -d '\n'
  else
    head -c 32 /dev/urandom | base64 | tr -d '\n'
  fi
}

get_env() {
  [[ -f .env ]] || { echo ""; return; }
  grep -E "^$1=" .env | head -n1 | cut -d'=' -f2-
}

is_placeholder() {
  local v="$1"
  [[ -z "$v" || ${#v} -lt 16 || "$v" =~ replace-with-|change-me|changeme|123456 ]]
}

set_env_if_needed() {
  local key="$1" val="$2" force="${3:-0}"
  touch .env
  if grep -qE "^${key}=" .env; then
    local curr
    curr="$(get_env "$key")"
    if [[ "$force" -eq 0 ]] && ! is_placeholder "$curr"; then
      return 0
    fi
    local tmp
    tmp="$(mktemp)"
    awk -v k="$key" -v v="$val" 'BEGIN{FS=OFS="="} $1==k {print k "=" v; next} {print}' .env > "$tmp" && mv "$tmp" .env
  else
    printf '%s=%s\n' "$key" "$val" >> .env
  fi
}

init_env() {
  local created=0
  if [[ ! -f .env ]]; then
    [[ -f .env.example ]] || { echo "[ERR] 未找到 .env.example"; return 1; }
    cp .env.example .env
    created=1
    echo "    [OK] 已从 .env.example 初始化 .env"
  fi
  local web_port mysql_pwd root_pwd mq_pwd minio_pwd
  web_port="$(get_env SMARTDOC_WEB_PORT)"; [[ -z "$web_port" ]] && web_port="8088"
  mysql_pwd="$(get_env MYSQL_PASSWORD)"; is_placeholder "$mysql_pwd" && mysql_pwd="$(rand_secret)"
  root_pwd="$(get_env MYSQL_ROOT_PASSWORD)"; is_placeholder "$root_pwd" && root_pwd="$(rand_secret)"
  mq_pwd="$(get_env RABBITMQ_PASSWORD)"; is_placeholder "$mq_pwd" && mq_pwd="$(rand_secret)"
  minio_pwd="$(get_env MINIO_SECRET_KEY)"; is_placeholder "$minio_pwd" && minio_pwd="$(rand_secret)"

  if [[ "$created" -eq 1 ]]; then
    set_env_if_needed SMARTDOC_WEB_PORT "$web_port" 1
    set_env_if_needed MYSQL_HOST mysql 1
    set_env_if_needed MYSQL_USERNAME smartdoc 1
    set_env_if_needed REDIS_HOST redis 1
    set_env_if_needed RABBITMQ_HOST rabbitmq 1
    set_env_if_needed RABBITMQ_USERNAME smartdoc 1
    set_env_if_needed RABBITMQ_DEFAULT_USER smartdoc 1
    set_env_if_needed MINIO_ENDPOINT "http://minio:9000" 1
    set_env_if_needed MINIO_ACCESS_KEY smartdoc 1
    set_env_if_needed MINIO_ROOT_USER smartdoc 1
    set_env_if_needed JWT_ACTIVE_KID current 1
    set_env_if_needed SMARTDOC_BOOTSTRAP_ADMIN_USERNAME admin 1
    set_env_if_needed SMARTDOC_BOOTSTRAP_ADMIN_EMAIL admin@example.com 1
    set_env_if_needed SMARTDOC_BOOTSTRAP_ADMIN_PHONE 13800000000 1
  fi
  set_env_if_needed MYSQL_PASSWORD "$mysql_pwd" 0
  set_env_if_needed MYSQL_ROOT_PASSWORD "$root_pwd" 0
  set_env_if_needed RABBITMQ_PASSWORD "$mq_pwd" 0
  set_env_if_needed RABBITMQ_DEFAULT_PASS "$mq_pwd" 0
  set_env_if_needed MINIO_SECRET_KEY "$minio_pwd" 0
  set_env_if_needed MINIO_ROOT_PASSWORD "$minio_pwd" 0
  set_env_if_needed JWT_KEYS "current:$(rand_secret)" 0
  set_env_if_needed INTERNAL_SERVICE_TOKEN "$(rand_secret)" 0
  set_env_if_needed SMARTDOC_AI_CREDENTIAL_MASTER_KEY "$(rand_secret)" 0
  if is_placeholder "$(get_env SMARTDOC_BOOTSTRAP_ADMIN_PASSWORD)"; then
    set_env_if_needed SMARTDOC_BOOTSTRAP_ADMIN_PASSWORD "$(rand_secret)" 1
    echo "    [提示] 已生成随机管理员初始密码并写入 .env (SMARTDOC_BOOTSTRAP_ADMIN_PASSWORD)"
  fi
  local origin="http://localhost:${web_port}"
  local cors
  cors="$(get_env CORS_ALLOWED_ORIGINS)"
  if [[ -z "$cors" ]]; then
    set_env_if_needed CORS_ALLOWED_ORIGINS "$origin" 1
  elif [[ ",$cors," != *",$origin,"* ]]; then
    set_env_if_needed CORS_ALLOWED_ORIGINS "${cors},${origin}" 1
  fi
  echo "    [OK] .env 密钥校验修复完成"
}

run_audit() {
  local record_fix="${1:-1}"
  PASS=0; WARN=0; FAIL=0
  FIX_IDS=(); FIX_LABELS=()

  echo "================================================================"
  echo "  SmartDoc 新设备环境体检 ($OS_TYPE)"
  echo "  仓库路径: $REPO_ROOT"
  echo "================================================================"

  # 1. 硬件基线
  echo -e "\n[1/5] 硬件与系统基线"
  local cpus=1
  if command -v nproc >/dev/null 2>&1; then cpus="$(nproc)"; elif command -v sysctl >/dev/null 2>&1; then cpus="$(sysctl -n hw.ncpu 2>/dev/null || echo 1)"; fi
  [[ "$cpus" -ge 4 ]] && log_pass "CPU 核心: ${cpus} 核 (>= 4)" || log_warn "CPU 核心偏少: ${cpus} 核 (推荐 >= 4)"

  local ram_gb=0
  if [[ "$OS_TYPE" == "Darwin" ]]; then
    ram_gb=$(( $(sysctl -n hw.memsize 2>/dev/null || echo 0) / 1024 / 1024 / 1024 ))
  elif [[ -f /proc/meminfo ]]; then
    ram_gb=$(( $(awk '/MemTotal/ {print $2}' /proc/meminfo) / 1024 / 1024 ))
  fi
  if [[ "$ram_gb" -ge 15 ]]; then log_pass "物理内存: ${ram_gb} GB (充裕)"
  elif [[ "$ram_gb" -ge 7 ]]; then log_warn "物理内存: ${ram_gb} GB (推荐 16 GB)"
  else log_fail "物理内存不足: ${ram_gb} GB (至少 8 GB)"; fi

  local free_gb
  free_gb="$(df -Pk "$REPO_ROOT" | awk 'NR==2 {print int($4/1024/1024)}')"
  if [[ "$free_gb" -ge 15 ]]; then log_pass "磁盘可用空间: ${free_gb} GB (>= 15 GB)"
  elif [[ "$free_gb" -ge 8 ]]; then log_warn "磁盘可用空间偏紧: ${free_gb} GB (推荐 >= 15 GB)"
  else log_fail "磁盘可用空间不足: ${free_gb} GB (至少 15 GB)"; fi

  # 2. 核心运行依赖
  echo -e "\n[2/5] 核心运行依赖"
  if command -v git >/dev/null 2>&1; then
    local gv; gv="$(extract_ver "$(git --version)")"
    ver_ge "$gv" "2.30.0" && log_pass "Git: $gv (>= 2.30.0)" || { log_warn "Git 版本偏低: $gv"; [[ $record_fix -eq 1 ]] && queue_fix git "安装/升级 Git"; }
  else
    log_fail "Git 未安装"; [[ $record_fix -eq 1 ]] && queue_fix git "安装 Git"
  fi

  local docker_ready=0
  if command -v docker >/dev/null 2>&1; then
    local dv; dv="$(extract_ver "$(docker --version)")"
    ver_ge "$dv" "24.0.0" && log_pass "Docker Engine: $dv (>= 24.0.0)" || { log_fail "Docker 版本过低: $dv"; [[ $record_fix -eq 1 ]] && queue_fix docker "安装/升级 Docker"; }
    local cv; cv="$(extract_ver "$(docker compose version 2>/dev/null || echo 0.0.0)")"
    ver_ge "$cv" "2.20.0" && log_pass "Docker Compose: $cv (>= 2.20.0)" || { log_fail "Docker Compose 缺失或过低: $cv"; [[ $record_fix -eq 1 ]] && queue_fix docker "安装/升级 Docker (含 Compose v2)"; }
    if docker info >/dev/null 2>&1; then
      docker_ready=1
      log_pass "Docker 守护进程: 运行中"
    else
      log_fail "Docker 守护进程未启动"
      [[ $record_fix -eq 1 ]] && queue_fix docker-start "启动 Docker 服务"
    fi
  else
    log_fail "Docker 未安装"
    [[ $record_fix -eq 1 ]] && queue_fix docker "一键安装 Docker"
  fi

  if [[ "$SKIP_OLLAMA" -eq 0 ]]; then
    if command -v ollama >/dev/null 2>&1; then
      local ov; ov="$(extract_ver "$(ollama --version 2>&1)")"
      [[ -n "$ov" ]] && ver_ge "$ov" "0.3.0" && log_pass "Ollama: $ov (>= 0.3.0)" || log_warn "Ollama 版本偏低或未知: ${ov:-unknown}"
      if curl -sf --max-time 3 "$OLLAMA_URL/api/tags" | grep -q "$OLLAMA_MODEL"; then
        log_pass "Ollama 模型已就绪: $OLLAMA_MODEL"
      else
        log_warn "Ollama 未运行或缺少模型: $OLLAMA_MODEL"
        [[ $record_fix -eq 1 ]] && queue_fix ollama-pull "启动 Ollama 并拉取 $OLLAMA_MODEL"
      fi
    else
      log_warn "Ollama 未安装（纯云端演示可忽略，涉密离线推理必需）"
      [[ $record_fix -eq 1 ]] && queue_fix ollama "安装 Ollama 并拉取 $OLLAMA_MODEL"
    fi
  fi

  # 3. 可选开发工具链
  echo -e "\n[3/5] 源码开发工具链"
  if [[ "$INCLUDE_DEV" -eq 1 ]]; then
    if command -v java >/dev/null 2>&1; then
      local jv; jv="$(extract_ver "$(java -version 2>&1)")"
      [[ "$jv" == 17.* ]] && log_pass "JDK: $jv (17.x)" || { log_warn "JDK 主版本非 17: $jv"; [[ $record_fix -eq 1 ]] && queue_fix dev-jdk "安装 JDK 17"; }
    else
      log_fail "JDK 17 未安装"; [[ $record_fix -eq 1 ]] && queue_fix dev-jdk "安装 JDK 17"
    fi
    if command -v node >/dev/null 2>&1; then
      local nv; nv="$(extract_ver "$(node -v)")"
      ver_ge "$nv" "18.18.0" && log_pass "Node.js: $nv" || { log_fail "Node.js 版本过低: $nv"; [[ $record_fix -eq 1 ]] && queue_fix dev-node "升级 Node.js LTS"; }
    else
      log_fail "Node.js 未安装"; [[ $record_fix -eq 1 ]] && queue_fix dev-node "安装 Node.js LTS"
    fi
    if command -v mvn >/dev/null 2>&1 || [[ -x ./mvnw ]]; then
      log_pass "Maven: 已就绪 (mvn 或 ./mvnw)"
    else
      log_warn "Maven 未安装"; [[ $record_fix -eq 1 ]] && queue_fix dev-maven "安装 Maven"
    fi
  else
    echo "  (Docker 演示模式无需宿主机 JDK/Node/Maven；如需本地开发请加 --include-dev)"
  fi

  # 4. 中间件镜像检查
  echo -e "\n[4/5] 项目中间件锁定镜像"
  local imgs=("mysql:8.0" "redis/redis-stack-server:7.2.0-v20" "rabbitmq:3.8-management" "minio/minio:RELEASE.2024-06-13T22-53-53Z" "clamav/clamav:1.4")
  if [[ "$docker_ready" -eq 1 ]]; then
    local local_imgs; local_imgs="$(docker images --format '{{.Repository}}:{{.Tag}}' 2>/dev/null)"
    for img in "${imgs[@]}"; do
      if echo "$local_imgs" | grep -Fxq "$img"; then
        log_pass "镜像已缓存: $img"
      else
        log_warn "镜像未缓存: $img"
        [[ $record_fix -eq 1 ]] && queue_fix "pull:$img" "预拉取镜像 $img"
      fi
    done
  else
    log_warn "Docker 未运行，跳过中间件镜像检查"
  fi

  # 5. 项目配置与端口
  echo -e "\n[5/5] 项目配置 (.env) 与端口"
  local web_port; web_port="$(get_env SMARTDOC_WEB_PORT)"; [[ -z "$web_port" ]] && web_port="8088"
  if [[ ! -f .env ]]; then
    log_fail ".env 缺失"
    [[ $record_fix -eq 1 ]] && queue_fix env "从 .env.example 初始化 .env 并生成随机强密钥"
  else
    local weak=0
    for k in MYSQL_ROOT_PASSWORD MYSQL_PASSWORD RABBITMQ_PASSWORD MINIO_SECRET_KEY JWT_KEYS INTERNAL_SERVICE_TOKEN SMARTDOC_AI_CREDENTIAL_MASTER_KEY; do
      is_placeholder "$(get_env "$k")" && weak=$((weak+1))
    done
    if [[ "$weak" -eq 0 ]]; then
      log_pass ".env 关键密钥: 7/7 达标"
    else
      log_fail ".env 有 $weak 项密钥缺失或仍为占位符"
      [[ $record_fix -eq 1 ]] && queue_fix env "为 .env 占位/缺失密钥生成强随机值"
    fi
    if [[ -n "$(get_env OPENAI_API_KEY)" || -n "$(get_env DASHSCOPE_API_KEY)" ]]; then
      log_pass "云端 AI API Key: 已配置"
    else
      log_warn "云端 AI API Key 未配置（纯本地 Ollama 可忽略）"
    fi
  fi

  if [[ "$docker_ready" -eq 1 ]] && docker compose --env-file .env -f docker-compose.yml -f docker-compose.quickstart.yml config --quiet 2>/dev/null; then
    log_pass "Compose 编排配置校验通过"
  elif [[ -f .env ]]; then
    log_warn "Compose 编排校验未通过（请确认 Docker 与 .env 已就绪）"
  fi

  echo "----------------------------------------------------------------"
  echo "汇总: PASS=$PASS  WARN=$WARN  FAIL=$FAIL  可自动修复=${#FIX_IDS[@]}"
  echo "----------------------------------------------------------------"
}

apply_fix() {
  local id="$1"
  echo ">>> 执行修复: $id"
  case "$id" in
    git)
      if [[ "$OS_TYPE" == "Darwin" ]]; then brew install git || brew upgrade git
      elif command -v apt-get >/dev/null 2>&1; then sudo apt-get update && sudo apt-get install -y git
      elif command -v dnf >/dev/null 2>&1; then sudo dnf install -y git; fi ;;
    docker)
      if [[ "$OS_TYPE" == "Darwin" ]]; then brew install --cask docker || brew upgrade --cask docker
      else curl -fsSL https://get.docker.com | sh; fi ;;
    docker-start)
      if [[ "$OS_TYPE" == "Darwin" ]]; then open -a Docker && sleep 10
      else sudo systemctl start docker || sudo service docker start; fi ;;
    ollama)
      if [[ "$OS_TYPE" == "Darwin" ]]; then brew install ollama && (nohup ollama serve >/dev/null 2>&1 &); sleep 3; ollama pull "$OLLAMA_MODEL"
      else curl -fsSL https://ollama.com/install.sh | sh && (nohup ollama serve >/dev/null 2>&1 &); sleep 3; ollama pull "$OLLAMA_MODEL"; fi ;;
    ollama-pull)
      curl -sf --max-time 2 "$OLLAMA_URL/api/tags" >/dev/null 2>&1 || (nohup ollama serve >/dev/null 2>&1 & sleep 3)
      ollama pull "$OLLAMA_MODEL" ;;
    dev-jdk)
      if [[ "$OS_TYPE" == "Darwin" ]]; then brew install --cask temurin@17
      elif command -v apt-get >/dev/null 2>&1; then sudo apt-get update && sudo apt-get install -y openjdk-17-jdk
      elif command -v dnf >/dev/null 2>&1; then sudo dnf install -y java-17-openjdk-devel; fi ;;
    dev-node)
      if [[ "$OS_TYPE" == "Darwin" ]]; then brew install node@20 || brew upgrade node@20
      elif command -v apt-get >/dev/null 2>&1; then sudo apt-get update && sudo apt-get install -y nodejs npm
      elif command -v dnf >/dev/null 2>&1; then sudo dnf install -y nodejs npm; fi ;;
    dev-maven)
      if [[ "$OS_TYPE" == "Darwin" ]]; then brew install maven
      elif command -v apt-get >/dev/null 2>&1; then sudo apt-get update && sudo apt-get install -y maven
      elif command -v dnf >/dev/null 2>&1; then sudo dnf install -y maven; fi ;;
    env) init_env ;;
    pull:*) docker pull "${id#pull:}" ;;
  esac
}

run_audit 1

DO_FIX=0
if [[ "${#FIX_IDS[@]}" -gt 0 && "$CHECK_ONLY" -eq 0 ]]; then
  if [[ "$AUTO_FIX" -eq 1 ]]; then
    DO_FIX=1
  else
    echo "检测到以下可自动修复项目："
    for i in "${!FIX_LABELS[@]}"; do
      echo "  $((i+1)). ${FIX_LABELS[$i]}"
    done
    read -r -p "是否立即执行以上修复? [y/N] " ans
    [[ "$ans" =~ ^[Yy] ]] && DO_FIX=1
  fi
fi

if [[ "$DO_FIX" -eq 1 ]]; then
  for id in "${FIX_IDS[@]}"; do apply_fix "$id"; done
  echo -e "\n==================== 修复后复检 ===================="
  run_audit 0
fi

if [[ "$FAIL" -eq 0 && "$START_AFTER" -eq 1 && "$CHECK_ONLY" -eq 0 ]]; then
  exec "$SCRIPT_DIR/quickstart.sh"
fi

if [[ "$FAIL" -gt 0 ]]; then
  echo "仍有 $FAIL 项必需条件未满足，可执行: ./deploy/setup-laptop.sh --auto-fix"
  exit 1
fi
echo "当前设备已满足 SmartDoc 演示部署条件！启动命令: ./deploy/quickstart.sh"
exit 0
