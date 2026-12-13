#!/usr/bin/env bash
# 데모 조직 데이터(직급 7개, 부서 7개, 직원 9명)를 넣고 기존 데모·관리자 계정을 부서에 배치한다.
# 부서가 하나라도 있으면 이미 조직을 만든 DB로 보고 아무것도 하지 않는다.
# seed-accounts.sh를 먼저 실행해야 한다. 새 직원 비밀번호는 데모 비밀번호와 같다.
set -euo pipefail
cd "$(dirname "$0")/.."

mysql_exec() {
  docker compose exec -T db sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql --default-character-set=utf8mb4 -N -u "$MYSQL_USER" "$MYSQL_DATABASE"'
}

if [[ "$(echo "SELECT COUNT(*) FROM usertbl WHERE login_id = 'demo-writer';" | mysql_exec)" != 1 ]]; then
  echo 'Run ./deploy/seed-accounts.sh first.' >&2
  exit 1
fi
if [[ "$(echo 'SELECT COUNT(*) FROM departmenttbl;' | mysql_exec)" != 0 ]]; then
  echo 'Departments already exist; demo organization was not added.'
  exit 0
fi

mysql_exec < deploy/demo-data.sql
echo 'Demo organization added:'
echo "SELECT d.department_name, COUNT(u.user_id) FROM departmenttbl d LEFT JOIN usertbl u ON u.department_id = d.department_id GROUP BY d.department_id ORDER BY d.department_id;" | mysql_exec
