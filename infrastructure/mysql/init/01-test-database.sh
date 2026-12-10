#!/bin/sh
# Runs once, on first initialisation of the MySQL volume. Creates the integration-test database (qai_it)
# and grants the application user access to it. Credentials come from the container environment.
set -eu

mysql -u root -p"${MYSQL_ROOT_PASSWORD}" <<SQL
CREATE DATABASE IF NOT EXISTS qai_it CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
GRANT ALL PRIVILEGES ON qai_it.* TO '${MYSQL_USER}'@'%';
FLUSH PRIVILEGES;
SQL
