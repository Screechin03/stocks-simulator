#!/usr/bin/env bash
# Runs the exchange on a server, with compose.prod.yaml. See DEPLOY.md.
#   ./deploy.sh init tilt.example.com   once: makes .env with random passwords for that domain
#   ./deploy.sh up                      build and start (again after every git pull)
#   ./deploy.sh status | logs [service] | down
set -euo pipefail
cd "$(dirname "$0")"
COMPOSE=(docker compose -f compose.prod.yaml)

secret() { openssl rand -hex 24; }

init() {
  local domain=${1:?usage: ./deploy.sh init your.domain   (or: ./deploy.sh init local, to try it on this machine)}
  if [ -f .env ]; then echo ".env exists already. Delete it first if you really mean to start over."; exit 1; fi
  local site url
  if [ "$domain" = local ]; then
    site=":80"; url="http://localhost:8800"            # plain HTTP on this machine, port 8800
  else
    site="$domain"; url="https://$domain"              # Caddy fetches the certificate for this name
  fi
  umask 077                                            # .env is readable by you only
  cat > .env <<ENV
# Made by ./deploy.sh init on $(date -u +%Y-%m-%d). Never commit this file (git ignores it).
SITE_ADDRESS=$site
PUBLIC_URL=$url
$([ "$domain" = local ] && echo "HTTP_PORT=8800
HTTPS_PORT=8443")
MYSQL_ROOT_PASSWORD=$(secret)
LEDGER_DB_PASSWORD=$(secret)
ORDERS_DB_PASSWORD=$(secret)
AUTH_DB_PASSWORD=$(secret)
STRATEGIES_DB_PASSWORD=$(secret)
OPTIONS_DB_PASSWORD=$(secret)
BOT_PASSWORD=$(secret)
# Optional: the agents. Without a key everything else works.
GEMINI_API_KEY=
AGENT_RUNS_PER_DAY=100
AGENT_RUNS_PER_USER_PER_DAY=10
ENV
  echo "Wrote .env for $url. Add GEMINI_API_KEY to it if you want the agents, then: ./deploy.sh up"
}

case "${1:-}" in
  init)   init "${2:-}" ;;
  up)     [ -f .env ] || { echo "Run ./deploy.sh init your.domain first."; exit 1; }
          "${COMPOSE[@]}" up -d --build --remove-orphans
          echo "Starting. The first start takes a few minutes; watch it with ./deploy.sh status" ;;
  status) "${COMPOSE[@]}" ps --format 'table {{.Service}}\t{{.Status}}' ;;
  logs)   "${COMPOSE[@]}" logs -f --tail=200 ${2:-} ;;
  down)   "${COMPOSE[@]}" down ;;          # keeps the data; add -v by hand to wipe it
  *)      echo "usage: ./deploy.sh init <domain>|up|status|logs [service]|down"; exit 1 ;;
esac
