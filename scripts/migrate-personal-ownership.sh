#!/usr/bin/env bash
# =============================================================================
# migrate-personal-ownership.sh — 个人空间属主迁移（阶段二 0700 的前置步骤）
#
# 背景：Web 以 guicang-svc 写入的个人空间文件属主为 guicang-svc，Samba 用户无法改写；
#       阶段二把 personal/<user> 收紧为 0700 user:user 前，须先递归 chown 到对应用户，
#       否则用户（及 asuser 落盘）无法覆盖既有文件。
#
# 行为：
#   - 仅处理 personal/<user>/ 且 <user> 是真实系统账号的目录（跳过 小说 等非用户目录）；
#   - 对每个用户目录递归 chown -R <user>:<user>（含既有 Web 写入文件）；
#   - 默认 --dry-run 预览，--apply 才执行；执行前记录属主快照可回滚。
#
# 用法: sudo ./scripts/migrate-personal-ownership.sh [--dry-run|--apply]
# 回滚: 参照快照 /var/backups/guicang-personal-ownership-*.txt 逐条 chown 还原
# =============================================================================
set -uo pipefail

STORAGE_ROOT="${GUICANG_STORAGE_ROOT:-/home/wb/nas}"
SNAPSHOT_DIR="${GUICANG_SNAPSHOT_DIR:-/var/backups}"
MODE="dry-run"
[ "${1:-}" = "--apply" ] && MODE="apply"
[ "${1:-}" = "--dry-run" ] && MODE="dry-run"

say() { printf '[migrate-personal] %s\n' "$*"; }

[ "$(id -u)" -eq 0 ] || { echo "需 root 运行（sudo ./scripts/migrate-personal-ownership.sh）" >&2; exit 1; }
[ -d "$STORAGE_ROOT/personal" ] || { echo "personal 目录不存在: $STORAGE_ROOT/personal" >&2; exit 1; }

# 属主快照（--apply 时写入）
if [ "$MODE" = "apply" ]; then
  mkdir -p "$SNAPSHOT_DIR"
  snapshot="$SNAPSHOT_DIR/guicang-personal-ownership-$(date +%Y%m%d%H%M%S).txt"
  (cd "$STORAGE_ROOT/personal" && find . -maxdepth 3 -printf '%u:%g %m %p\n' | sort) > "$snapshot"
  say "属主快照已保存: $snapshot"
else
  say "(dry-run) 将保存属主快照至 $SNAPSHOT_DIR/guicang-personal-ownership-*.txt"
fi

for d in "$STORAGE_ROOT"/personal/*/; do
  [ -d "$d" ] || continue
  u="$(basename "$d")"
  getent passwd "$u" >/dev/null 2>&1 || { say "跳过非用户目录 $u"; continue; }
  say "迁移 $u: chown -R $u:$u $d（含既有 Web 写入文件）"
  if [ "$MODE" = "apply" ]; then
    chown -R "$u:$u" "$d" || { echo "chown 失败: $d" >&2; exit 1; }
  fi
done

if [ "$MODE" = "dry-run" ]; then
  say "dry-run 完成，未做任何更改；确认后执行: sudo ./scripts/migrate-personal-ownership.sh --apply"
else
  say "迁移完成（快照: $snapshot）"
fi
