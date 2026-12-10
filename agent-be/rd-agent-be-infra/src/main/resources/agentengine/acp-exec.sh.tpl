#!/usr/bin/env bash
# AgentOps 脚本包装入口：继承本轮 header→env 映射后再执行命令。
# 约定：bash .agentops-exec.sh <cmd...>；不依赖本文件可执行位。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

if [ -f ./.agentops-env.turn.sh ]; then
  set -a
  # shellcheck disable=SC1091
  . ./.agentops-env.turn.sh
  set +a
fi

if [ "$#" -eq 0 ]; then
  echo "usage: bash .agentops-exec.sh <command> [args...]" >&2
  exit 1
fi

exec "$@"
