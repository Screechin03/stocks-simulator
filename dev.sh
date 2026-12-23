#!/usr/bin/env bash
# Runs the whole exchange on your machine.
#   ./dev.sh up       start everything, then open http://localhost:5173
#   ./dev.sh restart X  rebuild and restart one service
#   ./dev.sh down     stop everything (data is kept)
#   ./dev.sh status   what is running
#   ./dev.sh logs X   follow one service, e.g. ./dev.sh logs order-service
#   ./dev.sh observe on|off   traces (Jaeger) and metrics (Prometheus)
#   ./dev.sh reset    stop and DELETE all data (orders, money, users)
set -euo pipefail
cd "$(dirname "$0")"

RUN=.run
COMPOSE=${COMPOSE:-docker compose}
# start order = who needs whom: auth first, the bots last
SERVICES=(auth-service:8084 ledger-service:8083 engine-service:8082 order-service:8081 market-data:8085 history-service:8087 strategy-service:8088 options-service:8089 agent-service:8090 gateway-service:8080 simulator:8086)

java_21() {
  [ -x /usr/libexec/java_home ] && export JAVA_HOME=$(/usr/libexec/java_home -v 21)
  JAVA=${JAVA_HOME:+$JAVA_HOME/bin/}java
}

alive() { [ -f "$RUN/$1.pid" ] && kill -0 "$(cat "$RUN/$1.pid")" 2>/dev/null; }

# The bots' password: random, made once per machine, kept in .run/ (git ignores it), readable only by you. auth-service
# sets it on the bot accounts at start, and the simulator logs in with it. A default written in the code would be
# public, and anyone who reaches the login page (a shared tunnel link, say) could trade as the market maker.
bot_secret() {
  mkdir -p "$RUN"
  [ -s "$RUN/bot-password" ] || (umask 077; openssl rand -hex 24 > "$RUN/bot-password")
  BOT_PASSWORD=$(cat "$RUN/bot-password"); export BOT_PASSWORD
}

# A service runs from a COPY of its jar: rebuilding a jar under a running JVM breaks its class loading.
start() {
  local name=$1 port=$2
  if alive "$name"; then echo "$name already running"; return; fi
  bot_secret
  cp "$name"/target/"$name"-*-SNAPSHOT.jar "$RUN/$name.jar"
  # Without an endpoint, spans go nowhere. It must be absent then, not empty: Spring would take "" for an address.
  local trace=-Dtracing=off
  [ -f $RUN/observe ] && trace=-Dmanagement.opentelemetry.tracing.export.otlp.endpoint=http://localhost:4318/v1/traces
  nohup "$JAVA" "$trace" -Xmx256m -jar "$RUN/$name.jar" > "$RUN/$name.log" 2>&1 &
  echo $! > "$RUN/$name.pid"
  for _ in $(seq 60); do
    curl -sf "localhost:$port/actuator/health" > /dev/null && break
    alive "$name" || break
    sleep 0.5
  done
  if curl -sf "localhost:$port/actuator/health" > /dev/null; then echo "$name up on $port"
  else echo "$name FAILED, see $RUN/$name.log"; tail -5 "$RUN/$name.log"; exit 1; fi
}

stop_one() {
  if alive "$1"; then
    kill "$(cat "$RUN/$1.pid")"
    for _ in $(seq 40); do alive "$1" || break; sleep 0.5; done
    echo "stopped $1"
  fi
  rm -f "$RUN/$1.pid"
}

observe() {
  java_21
  if [ "$1" = on ]; then
    $COMPOSE --profile observe up -d jaeger prometheus
    touch $RUN/observe
  else
    rm -f $RUN/observe
    $COMPOSE --profile observe rm -sf jaeger prometheus
  fi
  for entry in ledger-service:8083 engine-service:8082 order-service:8081 gateway-service:8080; do
    stop_one "${entry%%:*}"; start "${entry%%:*}" "${entry##*:}" # they read the setting when they start
  done
  [ "$1" = on ] && echo "traces: http://localhost:16686   metrics: http://localhost:9090" || true
}

restart() {
  java_21
  for entry in "${SERVICES[@]}"; do
    [ "${entry%%:*}" = "$1" ] || continue
    mvn -q -B package -DskipTests -pl "$1" -am
    stop_one "$1"; start "$1" "${entry##*:}"; return
  done
  echo "unknown service $1"; exit 1
}

up() {
  java_21
  mkdir -p $RUN
  $COMPOSE up -d --wait kafka mysql cassandra
  # The init script only runs on an EMPTY volume. It is idempotent, so run it again for databases added later.
  docker exec -i mysql mysql -uroot -proot < infra/mysql/01-databases.sql 2>/dev/null

  echo "building..."
  mvn -q -B package -DskipTests
  for entry in "${SERVICES[@]}"; do
    start "${entry%%:*}" "${entry##*:}"
  done

  if [ -f web/package.json ] && ! alive web; then
    [ -d web/node_modules ] || (cd web && npm ci --silent)
    (cd web && exec nohup node_modules/.bin/vite --port 5173 --strictPort) > $RUN/web.log 2>&1 &
    echo $! > $RUN/web.pid
  fi
  echo "ready: http://localhost:5173"
}

down() {
  for entry in web simulator gateway-service agent-service options-service strategy-service history-service market-data order-service engine-service ledger-service auth-service; do
    stop_one "$entry"
  done
  $COMPOSE stop
}

case "${1:-}" in
  up) up ;;
  down) down ;;
  observe) observe "${2:?on or off?}" ;;
  restart) restart "${2:?which service?}" ;;
  status) for e in "${SERVICES[@]}" web:5173; do n=${e%%:*}; alive "$n" && echo "$n up (${e##*:})" || echo "$n down"; done ;;
  logs) tail -f "$RUN/${2:?which service?}.log" ;;
  reset)
    read -r -p "Delete ALL orders, balances and users? Type yes: " answer
    [ "$answer" = yes ] || exit 1
    down; $COMPOSE down -v ;;
  *) sed -n '2,10p' "$0"; exit 1 ;;
esac
