#!/usr/bin/env bash
# EC2(Linux)용 계정 추가. deploy/seed-demo.ps1과 같은 데모 계정 3개를 넣고,
# SIDEWORKS_ADMIN_PASSWORD가 있으면 역할별 관리자 계정도 넣는다.
#   sideworks-admin: SUPER_ADMIN(API로 만들 수 없어 DB에 직접 넣는다)
#   sideworks-hr:    HR_MANAGER(사용자·부서·직급 관리, 근태 관리)
# 이미 있는 계정의 비밀번호는 바꾸지 않는다.
set -euo pipefail
cd "$(dirname "$0")/.."

read_env() { sed -n "s/^$1=//p" .env | tr -d '\r'; }

hash_password() {
  local login="$1" password="$2" record
  record="$(printf '%s' "$password" | docker run --rm -i --entrypoint sh httpd:2.4-alpine -c 'htpasswd -niBC 10 "$1"' sh "$login")"
  if [[ ! "$record" =~ ^[-a-z]+:(\$2[aby]\$10\$[./A-Za-z0-9]{53})$ ]]; then
    echo "Could not hash the password for $login." >&2
    exit 1
  fi
  printf '%s' "${BASH_REMATCH[1]}"
}

demo_password="$(read_env SIDEWORKS_DEMO_PASSWORD)"
if [[ ! "$demo_password" =~ ^[A-Za-z0-9]{16,64}$ ]]; then
  echo 'Set SIDEWORKS_DEMO_PASSWORD in .env to 16-64 letters or digits.' >&2
  exit 1
fi

rows=()
for account in demo-writer demo-approver demo-delegate; do
  rows+=("('$account', '$(hash_password "$account" "$demo_password")', '$account', '$account', '2020-01-01', 'USER', 'ACTIVE', NOW(6), NOW(6))")
done

admin_password="$(read_env SIDEWORKS_ADMIN_PASSWORD)"
if [[ -n "$admin_password" ]]; then
  if [[ ! "$admin_password" =~ ^[A-Za-z0-9]{16,64}$ ]]; then
    echo 'SIDEWORKS_ADMIN_PASSWORD must be 16-64 letters or digits.' >&2
    exit 1
  fi
  rows+=("('sideworks-admin', '$(hash_password sideworks-admin "$admin_password")', '최고 관리자', 'sideworks-admin', '2020-01-01', 'SUPER_ADMIN', 'ACTIVE', NOW(6), NOW(6))")
  rows+=("('sideworks-hr', '$(hash_password sideworks-hr "$admin_password")', '인사 관리자', 'sideworks-hr', '2020-01-01', 'HR_MANAGER', 'ACTIVE', NOW(6), NOW(6))")
fi

joined="$(IFS=,; printf '%s' "${rows[*]}")"
sql="INSERT INTO usertbl (login_id, user_pass, user_name, employee_no, hire_date, user_role, status, created_at, updated_at)
VALUES ${joined} AS seed
ON DUPLICATE KEY UPDATE hire_date = IF(usertbl.hire_date IS NULL, seed.hire_date, usertbl.hire_date);"

printf '%s\n' "$sql" | docker compose exec -T db sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql --default-character-set=utf8mb4 -u "$MYSQL_USER" "$MYSQL_DATABASE"'
echo "Accounts available: demo-writer, demo-approver, demo-delegate${admin_password:+, sideworks-admin, sideworks-hr}"
