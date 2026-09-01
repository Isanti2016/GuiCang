#!/usr/bin/env bash
# =============================================================================
# upgrade.sh — 版本升级与回滚（宿主 systemd 部署版）
#
# 流程：备份数据 → 备份当前 jar → 编译新 jar → 替换 → systemctl restart
#       → 健康检查 → 通过即完成；失败自动回滚旧 jar + 重启
# 用法: sudo bash scripts/upgrade.sh
# 依赖: mvn（后端编译）、systemd 服务 guicang-backend、Nginx 8090 反代
# =============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
BACKEND_DIR="$REPO_ROOT/backend"
JAR_NAME="guicang-backend-0.0.1-SNAPSHOT.jar"
JAR_PATH="$BACKEND_DIR/target/$JAR_NAME"
SERVICE="guicang-backend"
HEALTH_URL="http://127.0.0.1:8080/api/v1/setup/status"
ROLLBACK_DIR="/var/backups/guicang/upgrade"

say() { printf '[upgrade] %s\n' "$*"; }
fail() { echo "[upgrade] 失败: $*" >&2; exit 1; }

[ "$(id -u)" -eq 0 ] || fail "请用 root 运行（需要替换 jar 与重启 systemd 服务）"
systemctl is-active "$SERVICE" >/dev/null 2>&1 || fail "服务 $SERVICE 未运行（先部署并启动）"

# 1. 备份数据（SQLite + 配置 + 权限快照）
say "备份数据"
bash "$SCRIPT_DIR/backup.sh" || say "备份警告（继续）"

# 2. 备份当前 jar（回滚用）
mkdir -p "$ROLLBACK_DIR"
OLD_BACKUP="$ROLLBACK_DIR/guicang-backend.pre-upgrade.jar"
if [ -f "$JAR_PATH" ]; then
  cp -f "$JAR_PATH" "$OLD_BACKUP"
  say "已备份当前 jar -> $OLD_BACKUP"
else
  say "警告：当前 jar 不存在（首次部署场景，跳过旧包备份）"
  rm -f "$OLD_BACKUP"
fi

# 3. 编译新 jar
say "编译后端（mvn package -DskipTests，可能需要 1-3 分钟）"
if command -v mvn >/dev/null 2>&1; then
  MVN=mvn
else
  MVN="$BACKEND_DIR/mvnw"
  [ -x "$MVN" ] || fail "未找到 mvn，也未找到 mvnw"
fi
( cd "$BACKEND_DIR" && JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}" "$MVN" -q package -DskipTests )
[ -f "$JAR_PATH" ] || fail "编译产物缺失: $JAR_PATH"

# 4. 健康检查（90s 窗口）
health_ok() {
  curl -fsS -o /dev/null --max-time 3 "$HEALTH_URL" 2>/dev/null
}
check_health() {
  local i
  for i in $(seq 1 18); do
    if health_ok; then return 0; fi
    sleep 5
  done
  return 1
}

# 5. 替换并重启
NEW_SHA="$(sha256sum "$JAR_PATH" | awk '{print $1}')"
say "替换 jar 并重启服务（sha256=$NEW_SHA）"
systemctl restart "$SERVICE"
if check_health; then
  say "升级完成（健康检查通过，Flyway 迁移已随启动应用）"
  exit 0
fi

# 6. 回滚
say "健康检查失败，回滚到旧 jar"
if [ -f "$OLD_BACKUP" ]; then
  cp -f "$OLD_BACKUP" "$JAR_PATH"
  systemctl restart "$SERVICE"
  if check_health; then
    say "回滚完成（旧版本已恢复）"
  else
    fail "回滚后健康检查仍失败，请人工介入。旧包: $OLD_BACKUP；数据备份: /var/backups/guicang"
  fi
else
  fail "无旧 jar 可回滚，请人工介入。数据备份: /var/backups/guicang"
fi
exit 1
