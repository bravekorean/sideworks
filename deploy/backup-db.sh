#!/usr/bin/env bash
# MySQL 컨테이너를 mysqldump로 덤프해 S3에 올린다. EC2 호스트에서 cron으로 실행한다(docs/aws-ec2.md).
# 호스트의 aws CLI가 EC2 IAM 역할로 인증한다. BACKUP_S3_URI 예: s3://<버킷>/db-backups
set -euo pipefail
cd "$(dirname "$0")/.."

uri="${BACKUP_S3_URI:-$(sed -n 's/^BACKUP_S3_URI=//p' .env | tr -d '\r')}"
if [[ ! "$uri" =~ ^s3://[a-z0-9.-]+/[A-Za-z0-9._/-]+$ ]]; then
  echo 'Set BACKUP_S3_URI in .env, e.g. s3://<bucket>/db-backups' >&2
  exit 1
fi

stamp="$(date -u +%Y%m%dT%H%M%SZ)"
docker compose exec -T db sh -c \
  'MYSQL_PWD="$MYSQL_PASSWORD" mysqldump --single-transaction --no-tablespaces --routines --triggers -u "$MYSQL_USER" "$MYSQL_DATABASE"' \
  | gzip \
  | aws s3 cp - "${uri%/}/sideworks-${stamp}.sql.gz" --sse AES256 --only-show-errors
echo "Uploaded ${uri%/}/sideworks-${stamp}.sql.gz"
