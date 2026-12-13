#!/usr/bin/env bash
# MySQL 컨테이너를 mysqldump로 덤프해 S3에 올린다. EC2 호스트에서 cron으로 실행한다(docs/aws-ec2.md).
# 호스트의 aws CLI가 EC2 IAM 역할로 인증한다. BACKUP_S3_URI 예: s3://<버킷>/db-backups
#
# 덤프를 S3로 바로 흘려보내면 mysqldump가 중간에 실패해도 aws CLI가 잘린 파일을 올린다.
# 그래서 로컬 임시 파일에 끝까지 받은 뒤, 종료 코드와 완료 표시를 확인하고 나서만 업로드한다.
set -euo pipefail
cd "$(dirname "$0")/.."

uri="${BACKUP_S3_URI:-$(sed -n 's/^BACKUP_S3_URI=//p' .env | tr -d '\r')}"
if [[ ! "$uri" =~ ^s3://[a-z0-9.-]+/[A-Za-z0-9._/-]+$ ]]; then
  echo 'Set BACKUP_S3_URI in .env, e.g. s3://<bucket>/db-backups' >&2
  exit 1
fi

workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT
dump="$workdir/dump.sql"
archive="$workdir/dump.sql.gz"

docker compose exec -T db sh -c \
  'MYSQL_PWD="$MYSQL_PASSWORD" mysqldump --single-transaction --no-tablespaces --routines --triggers -u "$MYSQL_USER" "$MYSQL_DATABASE"' \
  > "$dump"

# mysqldump는 정상 종료할 때만 마지막 줄에 완료 표시를 쓴다. 종료 코드가 0이어도 이 줄이 없으면 올리지 않는다.
if ! tail -n 1 "$dump" | grep -q '^-- Dump completed'; then
  echo 'mysqldump output is incomplete; backup was not uploaded.' >&2
  exit 1
fi

gzip -c "$dump" > "$archive"
gzip -t "$archive"

stamp="$(date -u +%Y%m%dT%H%M%SZ)"
target="${uri%/}/sideworks-${stamp}.sql.gz"
aws s3 cp "$archive" "$target" --sse AES256 --only-show-errors
echo "Uploaded $target"
