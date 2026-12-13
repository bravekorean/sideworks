#!/usr/bin/env bash
# EC2(Linux)용 계정 추가. deploy/seed-demo.ps1과 같은 데모 계정 3개를 넣고,
# 역할별 관리자 계정은 각자의 비밀번호 변수가 있을 때만 넣는다. 권한이 달라 비밀번호를 공유하지 않는다.
#   sideworks-admin: SUPER_ADMIN, SIDEWORKS_ADMIN_PASSWORD(API로 만들 수 없어 DB에 직접 넣는다)
#   sideworks-hr:    HR_MANAGER,  SIDEWORKS_HR_PASSWORD(사용자·부서·직급 관리, 근태 관리)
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

created=(demo-writer demo-approver demo-delegate)

add_admin() {
  local login="$1" variable="$2" name="$3" role="$4" password
  password="$(read_env "$variable")"
  [[ -z "$password" ]] && return 0
  if [[ ! "$password" =~ ^[A-Za-z0-9]{16,64}$ ]]; then
    echo "$variable must be 16-64 letters or digits." >&2
    exit 1
  fi
  if [[ "$password" == "$demo_password" ]]; then
    echo "$variable must differ from SIDEWORKS_DEMO_PASSWORD." >&2
    exit 1
  fi
  rows+=("('$login', '$(hash_password "$login" "$password")', '$name', '$login', '2020-01-01', '$role', 'ACTIVE', NOW(6), NOW(6))")
  created+=("$login")
}

if [[ -n "$(read_env SIDEWORKS_ADMIN_PASSWORD)" && "$(read_env SIDEWORKS_ADMIN_PASSWORD)" == "$(read_env SIDEWORKS_HR_PASSWORD)" ]]; then
  echo 'SIDEWORKS_ADMIN_PASSWORD and SIDEWORKS_HR_PASSWORD must differ.' >&2
  exit 1
fi
add_admin sideworks-admin SIDEWORKS_ADMIN_PASSWORD '최고 관리자' SUPER_ADMIN
add_admin sideworks-hr SIDEWORKS_HR_PASSWORD '인사 관리자' HR_MANAGER

joined="$(IFS=,; printf '%s' "${rows[*]}")"
sql="INSERT INTO usertbl (login_id, user_pass, user_name, employee_no, hire_date, user_role, status, created_at, updated_at)
VALUES ${joined} AS seed
ON DUPLICATE KEY UPDATE hire_date = IF(usertbl.hire_date IS NULL, seed.hire_date, usertbl.hire_date);"

printf '%s\n' "$sql" | docker compose exec -T db sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql --default-character-set=utf8mb4 -u "$MYSQL_USER" "$MYSQL_DATABASE"'
echo "Accounts available: $(IFS=,; printf '%s' "${created[*]}" | sed 's/,/, /g')"
