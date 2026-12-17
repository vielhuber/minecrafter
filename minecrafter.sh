#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

JAR="target/minecrafter.jar"
PID_FILE="run/bot.pid"
STATUS_FILE="run/status.json"
LOG_FILE="logs/bot.log"

is_running() {
    [[ -f "$PID_FILE" ]] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null
}

print_status() {
    if ! is_running; then
        echo "Bot läuft nicht."
        return 0
    fi

    echo "Bot läuft (PID $(cat "$PID_FILE"))."
    if [[ -f "$STATUS_FILE" ]]; then
        python3 - "$STATUS_FILE" <<'PY'
import json
import sys

with open(sys.argv[1], encoding="utf-8") as handle:
    state = json.load(handle)
print(f"Status:  {state.get('state', '?')}")
print(f"Server:  {state.get('server', '?')}")
print(f"Spieler: {state.get('username') or '-'}")
print(f"Stand:   {state.get('updated_at', '?')}")
if state.get("web"):
    print(f"Live:    {state['web']}")
PY
        if grep -q '"state":"STARTING"' "$STATUS_FILE" && [[ -f "$LOG_FILE" ]]; then
            print_login_hint
        fi
    fi
}

print_login_hint() {
    local direct_link
    direct_link="$(grep -a 'Direktlink: ' "$LOG_FILE" | tail -n 1 | sed 's/^.*Direktlink: //' || true)"
    [[ -n "$direct_link" ]] || return 0
    echo "Microsoft-Anmeldung offen, Code läuft nach fünf Minuten ab:"
    echo "  Link: $direct_link"
    echo "  Log:  tail -f $LOG_FILE"
}

start() {
    if is_running; then
        echo "Bot läuft bereits."
        print_status
        return 0
    fi

    if [[ ! -f config.yaml ]]; then
        echo "config.yaml fehlt. Vorlage kopieren: cp config.example.yaml config.yaml" >&2
        exit 1
    fi

    if [[ ! -f "$JAR" ]]; then
        echo "Baue den Bot zum ersten Mal ..."
        mvn -q -DskipTests package
    fi

    mkdir -p run logs
    # shellcheck disable=SC2086
    nohup java --enable-native-access=ALL-UNNAMED ${JAVA_OPTS:-} -jar "$JAR" >> "$LOG_FILE" 2>&1 &
    local pid=$!
    echo "$pid" > "$PID_FILE"

    sleep 3
    if ! kill -0 "$pid" 2>/dev/null; then
        echo "Start fehlgeschlagen. Letzte Ausgaben aus $LOG_FILE:" >&2
        tail -n 30 "$LOG_FILE" >&2
        rm -f "$PID_FILE"
        exit 1
    fi

    print_status
    echo "Log: tail -f $LOG_FILE"
}

stop_bot() {
    if ! is_running; then
        rm -f "$PID_FILE"
        echo "Bot läuft nicht."
        return 0
    fi

    local pid
    pid="$(cat "$PID_FILE")"
    echo "Stoppe Bot (PID $pid) ..."
    kill -TERM "$pid" 2>/dev/null || true

    for _ in $(seq 1 40); do
        if ! kill -0 "$pid" 2>/dev/null; then
            break
        fi
        sleep 0.5
    done

    if kill -0 "$pid" 2>/dev/null; then
        echo "Bot reagiert nicht, beende den Prozess hart."
        kill -KILL "$pid" 2>/dev/null || true
    fi

    rm -f "$PID_FILE"
    echo "Bot gestoppt."
}

case "${1:-}" in
    start)
        start
        ;;
    status)
        print_status
        ;;
    stop)
        stop_bot
        ;;
    *)
        echo "Verwendung: $0 start|status|stop" >&2
        exit 1
        ;;
esac
