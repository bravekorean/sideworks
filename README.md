# SideWorks

전자결재를 중심으로 계정·조직, 근태, 휴가, 알림을 연결한 개인 그룹웨어 프로젝트입니다. 기능 수를 늘리는 것보다 **결재 상태 전이, 데이터 정합성, 권한 경계**를 명확히 설계하고 검증하는 데 중점을 두었습니다.

| 영역 | 구현 범위 |
| --- | --- |
| 계정·조직 | JWT 로그인·재발급, 역할별 권한, 사용자·부서·직급 관리, 조직도 |
| 전자결재 | 작성·상신·다단계 승인·반려·취소, 참조자, 첨부파일, 문서 종류 관리 |
| 결재선 | 부서/공용 템플릿, 상신 전 결재자 조정, 기간제 결재 위임, 관리자 강제 종료 |
| 휴가·근태 | 연차 잔액·증감 이력, 휴가/반차 신청·취소, 출퇴근·근태 정정·캘린더 |
| 알림 | 결재 이벤트의 DB 저장, SSE 팝업, 알림함·읽음 처리 |

기술 스택: Java 21, Spring Boot 3.5, Spring Security, Spring Data JPA, QueryDSL, MySQL 8.0, React 19, MUI. AWS EC2·RDS·Nginx에서 V1 흐름을 한 차례 검증한 뒤 비용을 고려해 자원을 정리했고, 2026-12에 EC2 한 대(Docker Compose, MySQL 컨테이너)와 S3 첨부 저장소로 다시 배포했습니다. 비용 때문에 서버를 상시 켜 두지는 않습니다.

노트북에서 실행하고 검증하려면 [Docker Compose 배포 문서](docs/laptop-compose.md)를 참고하세요. AWS EC2와 S3에 배포하는 절차와 비용은 [AWS 배포 문서](docs/aws-ec2.md)에 있습니다.

## 설계 중점

대시보드 조회 최적화와 전자결재 SQL 튜닝의 전후 수치, 실행계획, 재현 방법은 [성능 개선 기록](PERFORMANCE.md)에 정리했습니다.

1. **결재선 템플릿과 실제 결재선 분리.** 템플릿은 상신을 돕는 원본이고, 상신 시 조정한 결재자·참조자는 문서별 결재선에 저장합니다. 이후 템플릿 변경이 진행 중인 문서에 소급되지 않습니다. 부서 템플릿은 해당 부서, 공용 템플릿은 전사에 제공하며 인사정보와 달라진 템플릿은 사용을 막습니다.
2. **승인 시 업무 데이터와 이력을 함께 변경.** 휴가 최종 승인에서는 잔액 차감과 사용 이력, 취소 승인에서는 복원 이력을 결재 상태 변경과 같은 트랜잭션에서 처리합니다. 같은 직원의 연차 처리는 사용자 행의 비관적 잠금으로 직렬화하고, 잔액의 `@Version`과 `(user_id, leave_year)` 유니크 제약을 추가 방어선으로 둡니다. `source_key`는 같은 업무 사건의 이력 중복을 막습니다. 선행 트랜잭션이 잠금을 쥔 동안 같은 문서·같은 직원의 후속 요청이 MySQL `performance_schema`에 행 잠금 대기로 잡히는 것을 확인한 뒤, 선행이 커밋하면 후속은 `APPROVAL_NOT_IN_PROGRESS`·`LEAVE_INSUFFICIENT_BALANCE`로 거절되고 롤백하면 정상 처리되는 것을 테스트로 검증했습니다. 같은 직원의 서로 다른 휴가 문서 두 건을 동시에 최종 승인하는 테스트에서는, 후속 승인이 사용자 잠금을 기다렸다 얻은 뒤에도 잠금 전 일반 조회로 고정된 스냅샷의 잔액을 읽어 `@Version` 충돌(409)로 실패하는 문제가 나왔습니다. 휴가 문서 승인은 문서 잠금 바로 다음에 작성자 행을 잠그도록 바꿔, 두 건 모두 승인되고 잔액 0.0일과 사용 이력(잔액 1.0 → 0.0)이 일치하는 것을 확인했습니다. 이 잠금 때문에 결재선과 무관한 요청까지 작성자 잠금을 기다리지 않도록, 휴가 문서 승인은 업무 트랜잭션 밖에서 남은 결재선의 처리 후보(원 결재자 또는 오늘 유효한 위임의 대결자)인지 위임 행까지 잠금 없이 먼저 확인합니다. 같은 직원의 휴가 신청 최종 승인(차감)과 다른 휴가의 취소 최종 승인(복원)이 겹치는 경우도, 어느 쪽이 먼저 커밋되든 최종 잔액과 이력 순서가 일치하는 것을 테스트로 확인했습니다. 개별 행 잠금의 대기 한도는 애플리케이션 커넥션마다 세션 변수 `innodb_lock_wait_timeout=5`로 지정하고, 한도 초과(1205)는 `LOCK_WAIT_TIMEOUT`, 데드락(1213)은 `LOCK_DEADLOCK`으로 409 응답합니다. 이 값은 요청 전체의 처리 시간 상한이 아니며, 배포 DB의 실제 설정은 확인하지 않았습니다.
3. **상태를 단일 컬럼으로 뭉개지 않음.** 문서의 전체 상태와 단계별 결재 상태를 구분합니다. 결재 대기함은 `문서 진행 중 AND 현재 단계 대기 중`을 함께 검사합니다. 출퇴근 기록, 지각·조퇴, 휴가 표시도 서로 다른 사실에서 계산합니다.
4. **대결은 저장하지 않고 그때그때 계산.** 결재선에는 원 결재자를 그대로 두고, 대기 단계의 실제 처리자를 조회·처리 시점의 위임 기간으로 정합니다. 기간 전부터 대기 중이던 문서도 시작일 0시부터 대결자가 처리하고, 기간이 끝나거나 위임을 취소하면 미처리 문서는 원 결재자에게 돌아옵니다. 대기함·대시보드 건수·상세·승인·반려가 같은 규칙을 쓰고, 승인·반려는 문서 잠금 뒤의 서버 시각과 위임의 잠금 읽기로 다시 판단합니다. 대결자가 작성자·참조자·다른 단계 참여자이면 그 문서는 원 결재자가 처리하고 "대결 불가"로 표시합니다. 실제 처리자는 결재선 `processed_by_id`와 이력에 남깁니다. 시작일 0시 이관, 기간 중 새 단계의 대결자 배정과 알림, 종료일 자정·위임 취소 시 복귀, 문서 잠금을 기다리는 사이 기간이 끝나거나 위임이 취소된 대결자의 승인 거부, 대결 불가 표시, 인사 권한이 없는 대결자의 근태 정정 처리 제외, 대기함·건수·상세·처리 권한의 처리자 일치, 기존 데이터 마이그레이션을 MySQL 통합 테스트 11건으로 검증했습니다. 위임이 걸린 사용자의 대기함 조회는 비용이 커지며, 측정값은 [성능 기록](PERFORMANCE.md#기간제-대결-규칙의-대기함-조회-비용)에 있습니다.
5. **알림의 저장과 실시간 전송 분리.** 알림 레코드는 결재 트랜잭션에 저장하고 SSE는 커밋 후 전송합니다. 연결이 끊겨도 알림함에서 다시 확인할 수 있으며, 조회·읽음 처리와 문서 열람 권한은 서버에서 검증합니다.

이 설계는 개인 프로젝트 규모에서 이해와 유지보수를 우선한 선택입니다. Redis·Kafka, 범용 워크플로 엔진, 자동 인사규정 계산, AI 문서 작성과 조직 통계는 현재 범위에 넣지 않았습니다.

## 프로젝트 구조도

한 개의 Spring Boot 애플리케이션 안에서 도메인별 책임을 나눴습니다. 아래 박스는 별도 마이크로서비스가 아닙니다.

```mermaid
flowchart LR
    Browser["React · MUI"] --> Security["Spring Security · JWT"]
    Security --> API["Controller"] --> Service["도메인 Service"]
    Service --> Repo["JPA · QueryDSL"] --> DB[(MySQL)]
    Service --> Approval["결재 상태·이력"]
    Approval --> Leave["휴가·연차 후처리"]
    Approval --> Attendance["근태 정정 후처리"]
    Approval --> Notification["알림 저장"]
    Notification -->|커밋 후| SSE["SSE · 브라우저"]
```

주요 패키지는 `auth`, `user`, `department`, `position`, `approval`, `leave`, `attendance`, `notification`입니다. React는 `frontend/`, 백엔드는 `src/main/java/`, 자동 테스트는 `src/test/java/`에 있습니다.

## DB ERD

아래는 핵심 PK·FK와 업무 관계를 보여 주는 **요약 ERD**입니다. 공통 시각 컬럼, 감사용 참조와 일부 독립 기준 테이블은 가독성을 위해 생략했습니다. 관계선은 테이블 소속을 뜻하며 전체 물리 FK 목록이나 실제 NULL 제약을 대체하지 않습니다. `approval_delegationtbl`은 이후 구현된 기간제 위임 테이블입니다.

### 계정·전자결재·알림

```mermaid
erDiagram
    departmenttbl o|--o{ departmenttbl : parent_department_id
    departmenttbl o|--o{ usertbl : department_id
    positiontbl o|--o{ usertbl : position_id
    usertbl o|--o{ departmenttbl : manager_user_id
    usertbl ||--o{ approvaltbl : writer_id
    approval_document_typetbl o|--o{ approvaltbl : document_type_id
    approvaltbl ||--o{ approval_linetbl : approval_id
    usertbl ||--o{ approval_linetbl : approver_id
    approvaltbl ||--o{ approval_cctbl : approval_id
    usertbl ||--o{ approval_cctbl : user_id
    approvaltbl ||--o{ approval_historytbl : approval_id
    approvaltbl ||--o{ approval_attachmenttbl : approval_id
    approvaltbl ||--o{ notificationtbl : approval_id
    usertbl ||--o{ notificationtbl : recipient_id
    departmenttbl o|--o{ approval_templatetbl : department_id
    approval_templatetbl ||--o{ approval_template_linetbl : approval_template_id
    approval_templatetbl ||--o{ approval_template_cctbl : approval_template_id
    usertbl ||--o{ approval_delegationtbl : delegator_id
    usertbl ||--o{ approval_delegationtbl : delegatee_id

    usertbl {
        bigint user_id PK
        bigint department_id FK
        bigint position_id FK
        varchar status
    }
    approvaltbl {
        bigint approval_id PK
        bigint writer_id FK
        bigint document_type_id FK
        varchar approval_status
        int current_step
    }
    approval_linetbl {
        bigint approval_line_id PK
        bigint approval_id FK
        bigint approver_id FK
        int approval_step
        varchar approval_status
    }
    approval_templatetbl {
        bigint approval_template_id PK
        bigint department_id FK
        varchar scope
        bigint version
    }
    notificationtbl {
        bigint notification_id PK
        bigint recipient_id FK
        bigint approval_id FK
        bigint approval_template_id
        varchar event_key
    }
```

`approval_template_linetbl`·`approval_template_cctbl`은 템플릿의 결재자·참조자이고, `approval_linetbl`·`approval_cctbl`은 문서별 실제 참여자입니다. 알림의 `approval_template_id`는 템플릿 차단 알림에 쓰는 선택적 참조이므로 위 다이어그램에 FK 선으로 표현하지 않았습니다.

### 휴가·연차·근태

```mermaid
erDiagram
    usertbl ||--o{ annual_leave_balancetbl : user_id
    annual_leave_balancetbl ||--o{ annual_leave_historytbl : balance_id
    annual_leave_balancetbl ||--o{ leave_requesttbl : balance_id
    approvaltbl ||--o| leave_requesttbl : approval_id
    leave_requesttbl ||--o{ leave_request_daytbl : leave_request_id
    leave_requesttbl ||--o{ leave_cancellationtbl : leave_request_id
    approvaltbl ||--o| leave_cancellationtbl : approval_id
    work_policytbl ||--o{ work_policy_daytbl : work_policy_id
    work_policytbl ||--o{ attendancetbl : work_policy_id
    usertbl ||--o{ attendancetbl : user_id
    approvaltbl ||--o| attendance_correctiontbl : approval_id
    usertbl ||--o{ attendance_correctiontbl : user_id
    usertbl ||--o{ attendance_change_historytbl : user_id

    annual_leave_balancetbl {
        bigint annual_leave_balance_id PK
        bigint user_id FK
        int leave_year
        decimal granted_days
        decimal remaining_days
        bigint version
    }
    annual_leave_historytbl {
        bigint annual_leave_history_id PK
        bigint balance_id FK
        varchar action_type
        varchar source_key UK
        decimal days_delta
    }
    leave_requesttbl {
        bigint leave_request_id PK
        bigint approval_id FK
        bigint balance_id FK
        decimal total_days
    }
    attendancetbl {
        bigint attendance_id PK
        bigint user_id FK
        date attendance_date
        bigint version
    }
```

`annual_leave_historytbl`의 `GRANT`·`USE`·`RESTORE`는 잔액 변경 원장입니다. 휴가와 근태 정정은 각각 결재 문서에 연결되며, 최종 승인 시점에 업무 데이터를 반영합니다. `employee_number_sequencetbl`, `work_schedule_exceptiontbl`은 다른 테이블과 물리 FK가 없는 독립 기준 데이터입니다.

### 무결성 선택

- `(user_id, leave_year)`, `(approval_id, approval_step)`, `(approval_id, user_id)`처럼 업무상 중복이 허용되지 않는 조합은 DB 유니크 제약으로 막습니다. 서비스 검증은 친절한 오류를 위한 1차 방어이고 제약조건은 동시 요청에 대한 최종 방어입니다.
- `departmenttbl.manager_user_id`와 `usertbl.department_id`는 순환 참조지만 관리자가 없는 부서를 먼저 만들 수 있도록 nullable을 허용합니다. 사용자는 이력 참조 때문에 물리 삭제보다 상태 변경을 사용합니다.
- `approvaltbl.document_type`과 `document_type_id`는 문자열 방식에서 문서 종류 마스터로 전환하면서 생긴 중복이지만, 지금은 `document_type`에 역할이 있습니다. 결재 처리는 문서 행을 잠근 뒤 문서 종류 FK를 따라가지 않고 이 값으로 휴가 잔액 변경 여부와 업무 처리기(휴가·취소·근태 정정)를 고릅니다. FK를 따라가는 일반 SELECT가 잠금보다 먼저 REPEATABLE READ 스냅샷을 고정하지 않게 하려는 것입니다. 값은 문서 종류를 지정할 때 동작 유형에서 함께 채워지므로 두 컬럼이 어긋나지 않습니다.
- 결재선·연차 잔액 등 수정 경쟁이 가능한 데이터에는 버전 또는 행 잠금을 사용합니다. 이력은 기존 행 수정 대신 새 행을 추가합니다.

## DB 스키마 변경 적용

운영 DB는 `ddl-auto=validate`로 실행하므로 인덱스와 스키마 변경을 Hibernate가 만들지 않습니다. 배포 전에 [마이그레이션 SQL](database/migrations)을 파일명 날짜 순서대로 직접 적용합니다. 순서와 확인 쿼리는 [적용 절차](database/migrations/README.md)에 있습니다.

## 트러블슈팅

### 만료된 Access Token 때문에 동시 API 요청이 실패

대시보드의 여러 요청이 동시에 만료 응답을 받자 요청마다 토큰 재발급을 시도할 수 있었습니다. [API 클라이언트](frontend/src/api/apiClient.jsx)에서 진행 중인 재발급 Promise를 공유하고, 나머지 요청은 그 결과를 기다린 뒤 새 토큰으로 재시도하도록 했습니다. 인증 요청과 이미 재시도한 요청은 다시 재발급하지 않아 반복 호출을 막습니다. 토큰 만료 시간을 줄여 브라우저 Network 탭에서 재발급과 원래 요청의 재시도를 확인했습니다. 이 조정은 **한 브라우저 탭 안의 요청**에 적용되며, 여러 탭 사이의 재발급 경쟁까지 해결했다고 주장하지 않습니다.

### 상신 취소 문서가 결재자 대기함에 남음

결재선 행이 `PENDING`인지만 조회하던 때에는 작성자가 상신을 취소해도 문서가 대기함에 남았습니다. 단계 상태는 그대로여도 문서 전체가 `CANCELED`라면 더는 처리 대상이 아닙니다. [대기함 조회 쿼리](src/main/java/com/example/sideworks/approval/repository/ApprovalRepositoryImpl.java)에 문서의 `IN_PROGRESS` 조건을 함께 적용했고, 취소 전후 결재자 화면에서 목록이 바뀌는 것을 확인했습니다. 문서 상태와 단계 상태를 별개로 저장할 때 조회 조건에도 두 상태의 관계를 반영해야 한다는 사례입니다.

### 같은 직원의 휴가 첨부 저장이 잔액 조회까지 막음

휴가·취소 신청은 트랜잭션 첫 쿼리에서 신청자의 사용자 행을 `SELECT … FOR UPDATE`로 잠가 같은 직원의 처리를 직렬화합니다. 그런데 첨부 파일 저장이 이 잠금 안에서 실행되어, 저장하는 동안 같은 직원의 잔액 조회(같은 행을 잠급니다)와 다른 신청이 기다렸습니다.

휴가·취소 첨부는 문서 ID가 없는 `unbound/{UUID}` 키로 잠금 **전에** 저장하고, 잠금 안에서는 첨부 행만 기록하도록 바꿨습니다. 문서를 먼저 만들고 나중에 잠그는 순서 변경은 고르지 않았습니다. InnoDB REPEATABLE READ에서는 첫 비잠금 일관 읽기가 스냅샷을 만들고, 이후 `FOR UPDATE`를 실행해도 그 스냅샷은 갱신되지 않습니다. 잠금 전에 일반 조회가 있으면 휴가 신청에서는 진행 중 신청량을 합산할 때, 취소 신청에서는 원 신청 상태와 진행 중 취소를 검사할 때 앞서 커밋된 요청을 놓칠 수 있습니다. 그래서 두 신청 모두 트랜잭션의 첫 SQL이 `usertbl … for update`인지 테스트로 고정했습니다. 신청이 업무 규칙·잠금 대기 초과·일부 파일 저장 실패로 롤백되면 미리 저장한 파일이 0개 남는 것도 확인했습니다. 첨부 저장에 300ms 지연을 넣었을 때 같은 직원의 잔액 조회 서비스 호출 p50이 323~328ms에서 5ms로 줄었습니다. 이 값은 트랜잭션 시작·종료, 행 잠금 획득, 잔액 조회를 함께 포함한 호출 시간입니다. 저장하는 동안 트랜잭션이 열려 있어 DB 커넥션 1개는 계속 점유합니다. [측정 기록](PERFORMANCE.md#휴가-첨부-저장을-사용자-잠금-밖으로)

이와 별도로 잠금 대기 정책도 바꿨습니다. 이전에는 애플리케이션이 세션 대기 한도를 지정하지 않아 MySQL 기본값(50초)을 따랐고, 한도 초과 예외가 500으로 응답됐습니다. 지금은 커넥션별 세션 설정으로 개별 행 잠금 대기를 5초로 제한하고 409로 응답합니다. 위 첨부 저장 전후 비교는 두 쪽 모두 이 5초·409 정책이 적용된 코드에서 측정했습니다.

### 선언한 의존성과 실제 선택된 버전이 다를 수 있음

Swagger 도입 후 전이 의존성의 보안 경고를 검토하면서 선언만 보지 않고 Gradle `dependencyInsight`로 최종 런타임 버전을 확인했습니다. 전체 의존성 관리를 바꾸는 대신 [빌드 설정](build.gradle)에서 `commons-lang3` 관리 버전만 지정했습니다. 2026-10-26 재확인 결과 `runtimeClasspath`에는 `commons-lang3:3.20.0`이 선택됩니다. 이는 **선택된 버전 확인**이지 전체 의존성의 취약점이 없다는 증명은 아닙니다.

## 검증 범위

- 2026-11-28: main `cb8749d`에서 백엔드 전체 테스트 318건을 한 번에 실행해 실패 0건(통과 303, 벤치마크 환경 변수 조건으로 건너뜀 15). DB 통합 테스트는 로컬 설정 파일 없이 Testcontainers MySQL 8을 사용하며, 기동·잠금 경합 테스트는 `mysql:8.0.44`로 고정했다. MySQL 컨테이너에서 동시 요청 2건(승인·연차)과 강제 종료 1건을 검증하고, 잠금 대기·대기 시간 초과·선행 커밋/롤백 후 결과는 LockContentionIntegrationTest에서 검증한다. 프론트 lint·프로덕션 빌드는 2026-10-26 기록.
- 2026-11-28: 다단계 문서의 잠금 대기 후 판단을 같은 테스트에 추가했다. 1단계 승인이 커밋되는 동안 들어온 2단계 승인·반려와 작성자 회수를 재현했고, 수정 전에는 잠금 전 일반 SELECT에서 고정된 REPEATABLE READ 스냅샷 때문에 2단계 처리가 거부되고 회수가 성공했다. 승인·반려·회수에서 문서 잠금을 업무 트랜잭션의 첫 SQL로 옮긴 뒤 세 경우 모두 잠금을 얻은 시점의 상태로 판단했다. 강제 종료는 권한·사유를 업무 트랜잭션 밖에서 먼저 확인하고 업무 트랜잭션을 문서 잠금으로 시작해, 같은 경합에서 종료가 성공하고 문서가 잠긴 동안 권한 없는 요청은 잠금을 기다리지 않고 거부된다. 전체 테스트 326건 실패 0건(건너뜀 15).
- 2026-12-13: main `9e82080`(AWS 배포 구성 PR #20 병합 후)에서 백엔드 `./gradlew clean build` 전체 테스트 390건 실패 0건(건너뜀 16, 벤치마크 환경 변수 조건). 프론트 `test:api`·`test:auth`·`lint`·`build` 통과. 이 실행은 Node 22.23.5에서 했고, CI는 `.nvmrc`의 Node 24.22.1을 쓴다.
- 2026-12-13: 사용자가 AWS EC2에 배포해 HTTPS 접속과 로그인을 확인했고, DB 백업을 매일 04:00 KST cron으로 실행하도록 설정했습니다. 백업 파일을 새 DB에 복원하는 리허설은 아직 하지 않았습니다(확인 필요).
- 2026-12-19: 로컬 격리 환경에서 k6로 결재 승인 API 부하를 측정했다. 서로 다른 문서에 초당 100건을 30초씩 2회 요청해 6,000건이 모두 승인됐고, 같은 문서에 100건을 요청하면 1건만 승인되고 99건은 409로 거절됐다. 로컬 PC 측정이라 운영 수용량을 뜻하지 않는다. [요약](PERFORMANCE.md#결재-승인-api-로컬-부하-실험) · [실험 조건과 전체 결과](load/README.md)
- 사용자가 실제 MySQL과 브라우저에서 휴가 차감·취소 복원, 반차 합산, SSE 알림, 템플릿·위임의 주요 흐름을 확인했습니다. 실제 DB의 병렬 요청·데드락·장애 복구·모든 인사 변경 경계까지 검증한 것은 아닙니다.

## 향후 확장 방향

배포 환경(비밀값 `.env`, Caddy HTTPS, SSE를 지원하는 프록시, 컨테이너 재시작 정책)과 매일 DB 백업은 [AWS 배포 문서](docs/aws-ec2.md)대로 구성했습니다. 남은 운영 과제는 다음과 같습니다.
- 복원 리허설: S3의 백업 덤프를 새 볼륨에 복원해 로그인·결재 조회까지 확인하고 절차를 문서에 남기기
- 장애 복구: 서버가 EC2 한 대라 인스턴스 장애 시 새 인스턴스에서 백업으로 복구하는 절차와 소요 시간 확인
