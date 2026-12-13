# AWS EC2 + S3 배포

EC2 한 대에서 [노트북 Compose](laptop-compose.md)와 같은 컨테이너(MySQL, Spring Boot, Nginx)를 GHCR 이미지로 실행하고, 앞에 Caddy를 두어 HTTPS를 붙입니다. 첨부 원본은 S3에, DB 백업은 같은 버킷의 다른 접두사에 둡니다. RDS는 쓰지 않습니다. 스키마는 새 볼륨일 때 `database/bootstrap` SQL로 만들고, Spring Boot는 `ddl-auto=validate`로 검증만 합니다.

```
브라우저 ─443─▶ Caddy(HTTPS, Let's Encrypt) ─▶ Nginx(frontend, /api 프록시) ─▶ Spring Boot ─▶ MySQL(컨테이너, EBS 볼륨)
                                                                                  └──▶ S3 approval-attachments/
cron(호스트) ─ mysqldump ─▶ S3 db-backups/
```

## 비용 (서울 리전, 2026-12 기준 대략값)

| 항목 | 사양 | 월 비용 |
| --- | --- | --- |
| EC2 | t3.small(2 vCPU, 2GB), 온디맨드 | 약 $19 |
| EBS | gp3 20GB | 약 $1.8 |
| 퍼블릭 IPv4 | 탄력적 IP 1개(인스턴스에 연결된 상태) | 약 $3.7 |
| S3 | 첨부·백업 수 GB 이하 | $1 미만 |
| 합계 | | 약 $25 |

3개월이면 약 $75입니다. 같은 계정에서 lancerpick도 돌고 있으면 두 서버 비용을 합쳐 크레딧 잔액과 비교합니다. 실제 요금은 [EC2 요금](https://aws.amazon.com/ec2/pricing/on-demand/)과 Billing 콘솔에서 확인합니다(확인 필요). 크레딧이 끝나기 전에 **Billing → Budgets**에 월 예산 알림을 걸어 둡니다.

## 1. AWS 준비 (콘솔, 한 번)

리전은 서울(`ap-northeast-2`)로 맞춥니다.

1. **S3 버킷**: 이름 예 `sideworks-<계정 구분자>`. 퍼블릭 액세스 차단 4개 모두 켬, 기본 암호화 SSE-S3, 버전 관리는 끔. 백업 정리를 위해 **관리 → 수명 주기 규칙**에 접두사 `db-backups/` 30일 후 만료를 추가합니다. 브라우저가 S3에 직접 접근하지 않으므로 CORS는 필요 없습니다.
2. **IAM 정책·역할**: 정책을 만들고 EC2용 역할(신뢰 대상: EC2)에 붙입니다. 액세스 키는 만들지 않습니다.

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Effect": "Allow",
         "Action": ["s3:PutObject", "s3:GetObject", "s3:DeleteObject"],
         "Resource": "arn:aws:s3:::<버킷 이름>/approval-attachments/*"
       },
       {
         "Effect": "Allow",
         "Action": "s3:PutObject",
         "Resource": "arn:aws:s3:::<버킷 이름>/db-backups/*"
       }
     ]
   }
   ```

   `s3:ListBucket`이 없어서 없는 첨부를 HEAD하면 S3가 404 대신 403을 줍니다. 앱은 이 경우를 `ATTACHMENT_STORAGE_FAILED`(500)로 응답합니다. DB에 있는 첨부만 조회하므로 정상 흐름에서는 생기지 않습니다.
3. **보안 그룹**: 인바운드 22(SSH, 내 IP만), 80, 443(TCP, 0.0.0.0/0), 443(UDP, HTTP/3, 선택). MySQL 3306은 열지 않습니다.
4. **EC2 인스턴스**: Amazon Linux 2023(x86_64), `t3.small`, 루트 볼륨 gp3 20GB, 위 보안 그룹과 IAM 역할 연결. 이미지가 `linux/amd64`라 ARM(t4g)은 쓰지 않습니다. 고급 세부 정보에서 **메타데이터 버전 V2 전용**, **메타데이터 응답 홉 제한 2**로 둡니다. 홉 제한이 1이면 컨테이너 안의 Spring Boot가 IAM 역할 자격 증명을 받지 못해 첨부 업로드가 실패합니다. 이미 만든 인스턴스는 **작업 → 인스턴스 설정 → 인스턴스 메타데이터 옵션 수정**에서 바꿉니다.
5. **탄력적 IP**를 할당해 인스턴스에 연결합니다. 재시작해도 주소와 HTTPS 인증서의 도메인이 유지됩니다.
6. **도메인**: 가진 도메인이 있으면 A 레코드를 탄력적 IP로 둡니다. 없으면 `<IP의 점을 대시로>.sslip.io`(예 `3-35-1-2.sslip.io`)를 쓰면 별도 DNS 설정 없이 그 IP로 풀립니다. sslip.io는 Let's Encrypt 발급 한도에 걸릴 수 있으며, 발급이 실패하면 Caddy 로그에 이유가 남습니다(확인 필요).

## 2. GHCR 이미지 준비

서버는 이미지를 빌드하지 않고 GHCR에서 받습니다. 정식 태그 조건은 [GHCR 이미지 실행](laptop-compose.md#ghcr-이미지-실행)과 같습니다. 이 문서의 S3 저장소가 포함된 커밋이 `main`에 병합되고 CI가 성공한 뒤 태그를 push합니다.

```bash
git tag v0.1.0 && git push origin v0.1.0
```

`sideworks-backend`, `sideworks-frontend` 패키지는 처음 발행되면 비공개입니다. 저장소가 공개이므로 GitHub **패키지 설정 → Change visibility → Public**으로 바꾸면 서버에서 로그인 없이 받을 수 있습니다. 비공개로 두려면 `read:packages` 권한의 classic PAT로 서버에서 `docker login ghcr.io`를 실행합니다.

## 3. 서버 설정 (SSH, 한 번)

```bash
# Docker와 Compose 플러그인. compose.ec2.yml의 !reset 때문에 Compose 2.24 이상이 필요하다.
sudo dnf install -y docker git cronie
sudo systemctl enable --now docker crond
sudo usermod -aG docker ec2-user
sudo mkdir -p /usr/local/lib/docker/cli-plugins
sudo curl -fsSL https://github.com/docker/compose/releases/latest/download/docker-compose-linux-x86_64 \
  -o /usr/local/lib/docker/cli-plugins/docker-compose
sudo chmod +x /usr/local/lib/docker/cli-plugins/docker-compose

# 2GB 메모리에 MySQL·JVM·Caddy를 함께 올리므로 스왑 2GB를 둔다.
sudo dd if=/dev/zero of=/swapfile bs=1M count=2048
sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile swap swap defaults 0 0' | sudo tee -a /etc/fstab
```

다시 로그인해 `docker` 그룹을 적용한 뒤 저장소를 받고 `.env`를 만듭니다. 비밀값은 서버에서 생성하고 Git에 올리지 않습니다.

```bash
git clone https://github.com/bravekorean/sideworks.git && cd sideworks
git checkout v0.1.0
secret() { openssl rand -hex 32; }
cat > .env <<EOF
COMPOSE_FILE=compose.yml:compose.ghcr.yml:compose.ec2.yml
SIDEWORKS_IMAGE_TAG=v0.1.0
SIDEWORKS_DOMAIN=<도메인 또는 x-x-x-x.sslip.io>
ATTACHMENT_S3_BUCKET=<버킷 이름>
ATTACHMENT_S3_REGION=ap-northeast-2
BACKUP_S3_URI=s3://<버킷 이름>/db-backups
MYSQL_PASSWORD=$(secret)
MYSQL_ROOT_PASSWORD=$(secret)
JWT_SECRET=$(secret)
SIDEWORKS_DEMO_PASSWORD=$(openssl rand -hex 12)
SIDEWORKS_ADMIN_PASSWORD=$(openssl rand -hex 16)
SIDEWORKS_HR_PASSWORD=$(openssl rand -hex 16)
EOF
chmod 600 .env
```

`COMPOSE_FILE` 덕분에 이후 모든 `docker compose` 명령이 세 파일을 함께 읽습니다.

## 4. 기동과 계정

```bash
docker compose pull
docker compose up -d --no-build --wait
docker compose ps
./deploy/seed-accounts.sh
grep -E '^SIDEWORKS_(DEMO|ADMIN|HR)_PASSWORD=' .env   # 로그인 비밀번호 확인
```

`seed-accounts.sh`는 아래 계정을 추가합니다. 최고 관리자는 API로 만들 수 없어 DB에 직접 넣습니다.

| 계정 | 역할 | 비밀번호 |
| --- | --- | --- |
| `demo-writer`, `demo-approver`, `demo-delegate` | USER | `SIDEWORKS_DEMO_PASSWORD` |
| `sideworks-admin` | SUPER_ADMIN(역할 부여 포함 전체 관리) | `SIDEWORKS_ADMIN_PASSWORD` |
| `sideworks-hr` | HR_MANAGER(사용자·부서·직급, 근태 관리) | `SIDEWORKS_HR_PASSWORD` |

관리자 계정은 각자의 비밀번호 변수가 있을 때만 만듭니다. 권한이 달라 두 관리자와 데모 계정은 비밀번호를 공유할 수 없고, 같으면 스크립트가 DB에 쓰기 전에 멈춥니다. 첫 로그인 뒤 비밀번호를 바꾸고, `.env`의 초기값은 지워도 됩니다. 이미 있는 계정의 비밀번호는 바꾸지 않습니다. 다른 사용자는 관리자 화면에서 만듭니다.

Caddy가 처음 기동할 때 인증서를 발급합니다. 발급 실패는 `docker compose logs caddy`로 확인합니다. 80 포트가 막혀 있으면 HTTP-01 검증이 실패합니다.

## 5. 백업

```bash
./deploy/backup-db.sh          # 한 번 실행해 S3에 올라가는지 확인
crontab -e                     # 매일 04:00 KST(19:00 UTC)
0 19 * * * cd /home/ec2-user/sideworks && ./deploy/backup-db.sh >> /home/ec2-user/sideworks-backup.log 2>&1
```

스크립트는 덤프를 서버의 임시 파일에 끝까지 받은 뒤, mysqldump 종료 코드와 마지막 줄의 완료 표시(`-- Dump completed`)를 확인하고 나서만 업로드합니다. 덤프가 중간에 실패하면 S3에 파일을 남기지 않고 0이 아닌 코드로 끝납니다. 첨부 원본은 S3에 있어 따로 백업하지 않습니다. 복원은 덤프를 받아 빈 DB에 적용합니다.

```bash
aws s3 cp s3://<버킷 이름>/db-backups/sideworks-<시각>.sql.gz - | gunzip \
  | docker compose exec -T db sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"'
```

## 6. 업데이트

새 태그를 발행한 뒤 서버에서 실행합니다. 스키마가 바뀌는 릴리스는 먼저 백업하고 [수동 마이그레이션 순서](../database/migrations/README.md)대로 SQL을 적용합니다.

```bash
git fetch --tags && git checkout v0.1.1
sed -i 's/^SIDEWORKS_IMAGE_TAG=.*/SIDEWORKS_IMAGE_TAG=v0.1.1/' .env
docker compose pull && docker compose up -d --no-build --wait
```

## 7. 배포 후 확인 (확인 필요)

- `https://<도메인>` 접속, 인증서 유효, `http://`가 `https://`로 이동
- 로그인 후 새로고침해도 세션 유지(Secure 쿠키)
- 품의서에 파일 첨부·상신·내려받기, S3 콘솔에서 `approval-attachments/` 아래 객체 확인
- 결재 승인 시 작성자 화면에 실시간 알림(SSE)이 오는지
- `docker compose restart` 뒤 같은 결재와 첨부가 그대로 보이는지
- `./deploy/backup-db.sh` 뒤 `db-backups/`에 파일 생성, 그 파일을 새 볼륨에 복원해 로그인·결재 조회가 되는지
- 첨부 업로드가 500이면 `docker compose logs backend`에서 `Attachment S3 upload failed`를 찾습니다. `SdkClientException`이면 대개 자격 증명 문제로, 메타데이터 홉 제한 2와 IAM 역할 연결을 확인합니다. `status=403`이면 IAM 정책의 버킷 이름·접두사를 확인합니다. 로그에는 키 노출을 막으려고 예외 메시지 대신 예외 클래스와 상태 코드만 남깁니다.
- 메모리 실측: 로그인·결재·첨부를 몇 번 실행한 뒤 `free -m`, `docker stats --no-stream`으로 컨테이너별 사용량과 스왑 사용을 확인합니다. 백엔드 `mem_limit 900m`은 힙(75%)에 메타스페이스·스레드 스택·직접 메모리가 더해진 값이라, 백엔드가 OOM으로 재시작하면(`docker compose ps`의 재시작 횟수, `docker inspect --format '{{.State.OOMKilled}}'`) 한도를 올리거나 `MaxRAMPercentage`를 낮춥니다.
- HTTPS 실검증: 브라우저 주소창의 인증서 발급자(Let's Encrypt)와 만료일, 개발자 도구에서 `refreshToken` 쿠키의 `Secure`·`HttpOnly`, 응답의 `Strict-Transport-Security` 헤더

## 설정 값

| 환경 변수 | 위치 | 설명 |
| --- | --- | --- |
| `ATTACHMENT_STORAGE_TYPE` | compose.ec2.yml | `s3`. 기본값 `local`은 `ATTACHMENT_STORAGE_PATH` 폴더를 쓴다 |
| `ATTACHMENT_S3_BUCKET`, `ATTACHMENT_S3_REGION` | .env | 첨부 버킷과 리전. 객체 키는 `approval-attachments/{문서 ID 또는 unbound}/{UUID}` |
| `SIDEWORKS_DOMAIN` | .env | Caddy 인증서 도메인. CORS 허용 출처 `https://<도메인>`도 이 값으로 정한다 |
| `APP_COOKIE_SECURE` | compose.ec2.yml | `true`. 리프레시 토큰 쿠키를 HTTPS에서만 보낸다 |
| `BACKUP_S3_URI` | .env | `deploy/backup-db.sh`가 덤프를 올릴 위치 |
