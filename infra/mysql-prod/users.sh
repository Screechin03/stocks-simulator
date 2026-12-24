#!/bin/bash
# One database and one user per service, with passwords from .env. Run by the one-shot "db-users" container on every
# start, after MySQL is healthy: everything here is safe to repeat, and ALTER USER means a password changed in .env
# takes effect at the next ./deploy.sh up, without wiping any data.
#
# Why not MySQL's /docker-entrypoint-initdb.d? Those files run only on the very first start, and whether a .sh there
# is run or sourced depends on its file permissions as the mount reports them. Explicit is easier to trust.
set -euo pipefail
export MYSQL_PWD=$MYSQL_ROOT_PASSWORD   # the client reads it from here: it never appears in a process list

for pair in "ledger:$LEDGER_DB_PASSWORD" "orders:$ORDERS_DB_PASSWORD" "auth:$AUTH_DB_PASSWORD" \
            "strategies:$STRATEGIES_DB_PASSWORD" "options:$OPTIONS_DB_PASSWORD"; do
  name=${pair%%:*}
  password=${pair#*:}
  [ -n "$password" ] || { echo "no password for $name in .env"; exit 1; }
  mysql -h mysql -uroot <<SQL
CREATE DATABASE IF NOT EXISTS \`$name\`;
CREATE USER IF NOT EXISTS '$name'@'%' IDENTIFIED BY '$password';
ALTER USER '$name'@'%' IDENTIFIED BY '$password';
GRANT ALL PRIVILEGES ON \`$name\`.* TO '$name'@'%';
SQL
  echo "database and user ready: $name"
done
