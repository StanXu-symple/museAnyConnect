#!/bin/sh
set -e

# 收紧默认掩码，确保 SQLite 数据库、WAL/SHM、滚动日志与初始化凭据文件新建时即为 0600，目录为 0700
umask 077

DATA_DIR="${MUSE_DATA_DIR:-/data}"
INIT_DIR="${MUSE_INIT_DIR:-${DATA_DIR}/init}"
SQLITE_DIR="${MUSE_SQLITE_DIR:-${DATA_DIR}/sqlite}"
LOG_DIR="${MUSE_LOG_DIR:-${DATA_DIR}/logs}"

# 若以 root 启动，先修正挂载数据卷与既有文件权限再降权为非 root 用户 muse (UID 10001) 重新执行本脚本
if [ "$(id -u)" = "0" ]; then
    mkdir -p "$DATA_DIR" "$INIT_DIR" "$SQLITE_DIR" "$LOG_DIR"
    chmod 700 "$DATA_DIR" "$INIT_DIR" "$SQLITE_DIR" "$LOG_DIR"
    find "$INIT_DIR" "$SQLITE_DIR" "$LOG_DIR" -maxdepth 1 -type f -exec chmod 600 {} + 2>/dev/null || true
    chown -R 10001:10001 "$DATA_DIR" "$INIT_DIR" "$SQLITE_DIR" "$LOG_DIR"
    export HOME=/app
    exec setpriv --reuid=10001 --regid=10001 --clear-groups /app/docker-entrypoint.sh "$@"
fi

mkdir -p "$INIT_DIR" "$SQLITE_DIR" "$LOG_DIR"
chmod 700 "$INIT_DIR" "$SQLITE_DIR" "$LOG_DIR" 2>/dev/null || true
find "$INIT_DIR" "$SQLITE_DIR" "$LOG_DIR" -maxdepth 1 -type f -exec chmod 600 {} + 2>/dev/null || true

# 同步主服务与内置侧车的共享鉴权令牌与服务端静态代理，避免单边配置不一致
if [ -z "${TG_BRIDGE_TOKEN:-}" ] && [ -n "${MUSE_TELEGRAM_BRIDGE_TOKEN:-}" ]; then
    export TG_BRIDGE_TOKEN="$MUSE_TELEGRAM_BRIDGE_TOKEN"
elif [ -z "${MUSE_TELEGRAM_BRIDGE_TOKEN:-}" ] && [ -n "${TG_BRIDGE_TOKEN:-}" ]; then
    export MUSE_TELEGRAM_BRIDGE_TOKEN="$TG_BRIDGE_TOKEN"
fi
if [ -z "${TG_BRIDGE_PROXY_URL:-}" ] && [ -n "${MUSE_OUTBOUND_PROXY_URL:-}" ]; then
    export TG_BRIDGE_PROXY_URL="$MUSE_OUTBOUND_PROXY_URL"
fi

EMBEDDED_BRIDGE="${MUSE_EMBEDDED_TG_BRIDGE:-true}"
BRIDGE_URL="${MUSE_TELEGRAM_BRIDGE_URL:-http://127.0.0.1:8081}"
BRIDGE_PID=""
JAVA_PID=""

# 仅允许在启用内置侧车且目标严格为固定本机端点 http://127.0.0.1:8081 时拉起侧车
should_start_embedded_bridge() {
    [ "$EMBEDDED_BRIDGE" = "true" ] || return 1
    [ -x /app/tg-user-bridge ] || return 1
    case "$BRIDGE_URL" in
        http://127.0.0.1:8081|http://127.0.0.1:8081/)
            return 0
            ;;
        *)
            return 1
            ;;
    esac
}

cleanup() {
    if [ -n "$JAVA_PID" ]; then
        kill -TERM "$JAVA_PID" 2>/dev/null || true
    fi
    if [ -n "$BRIDGE_PID" ]; then
        kill -TERM "$BRIDGE_PID" 2>/dev/null || true
    fi
}

trap cleanup TERM INT

if should_start_embedded_bridge; then
    # 若未显式指定侧车共享令牌，自动为当前容器生成 256-bit 随机临时密钥并同步给主服务与内置侧车（不打印明文）
    if [ -z "${TG_BRIDGE_TOKEN:-}" ]; then
        AUTO_BRIDGE_TOKEN="$(od -An -tx1 -N 32 /dev/urandom | tr -d ' \n')"
        export TG_BRIDGE_TOKEN="$AUTO_BRIDGE_TOKEN"
        export MUSE_TELEGRAM_BRIDGE_TOKEN="$AUTO_BRIDGE_TOKEN"
    fi
    export TG_BRIDGE_HOST="127.0.0.1"
    export TG_BRIDGE_PORT="8081"
    /app/tg-user-bridge &
    BRIDGE_PID=$!
fi

# 后台拉起 Java 主服务并由脚本转发退出信号，确保容器优雅停机
# shellcheck disable=SC2086
java $JAVA_OPTS -jar /app/app.jar &
JAVA_PID=$!

set +e
wait "$JAVA_PID"
EXIT_CODE=$?
set -e

if [ -n "$BRIDGE_PID" ]; then
    kill -TERM "$BRIDGE_PID" 2>/dev/null || true
    wait "$BRIDGE_PID" 2>/dev/null || true
fi

exit "$EXIT_CODE"
