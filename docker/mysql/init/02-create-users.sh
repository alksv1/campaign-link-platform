#!/usr/bin/env bash
# Run against the temporary MySQL socket on first initialization.
(
  set -eu
  # Escape quotes as SQL literals. Backslashes are literal in this session.
  short_password=${SHORT_DB_PASSWORD//\'/\'\'}
  campaign_password=${CAMPAIGN_DB_PASSWORD//\'/\'\'}
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket --binary-mode -uroot <<SQL
SET SESSION sql_mode = 'NO_BACKSLASH_ESCAPES';
CREATE USER 'shortlink'@'%' IDENTIFIED BY '$short_password';
CREATE USER 'campaign'@'%' IDENTIFIED BY '$campaign_password';
GRANT ALL ON \`short\_link\_db\`.* TO 'shortlink'@'%';
GRANT ALL ON \`campaign\_db\`.* TO 'campaign'@'%';
SQL
)
