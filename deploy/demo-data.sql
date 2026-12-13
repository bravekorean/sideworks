-- 데모용 조직 데이터: 직급, 부서, 직원. deploy/seed-demo-data.sh가 부서가 하나도 없을 때만 한 번 적용한다.
-- 새 직원의 비밀번호 해시는 demo-writer의 것을 복사하므로 seed-accounts.sh를 먼저 실행해야 한다(데모 비밀번호와 같다).
SET NAMES utf8mb4;
START TRANSACTION;

SET @now = CURRENT_TIMESTAMP(6);
SET @pass = (SELECT user_pass FROM usertbl WHERE login_id = 'demo-writer');

-- position_order는 1이 가장 높은 직급이다(조직도 정렬 기준).
INSERT INTO positiontbl (position_name, position_order, created_at, updated_at) VALUES
    ('대표', 1, @now, @now), ('이사', 2, @now, @now), ('부장', 3, @now, @now), ('차장', 4, @now, @now),
    ('과장', 5, @now, @now), ('대리', 6, @now, @now), ('사원', 7, @now, @now);

INSERT INTO departmenttbl (department_name, parent_department_id, status, created_at, updated_at) VALUES
    ('경영지원본부', NULL, 'ACTIVE', @now, @now),
    ('개발본부', NULL, 'ACTIVE', @now, @now),
    ('영업팀', NULL, 'ACTIVE', @now, @now);
SET @hq = (SELECT department_id FROM departmenttbl WHERE department_name = '경영지원본부');
SET @dev = (SELECT department_id FROM departmenttbl WHERE department_name = '개발본부');
SET @sales = (SELECT department_id FROM departmenttbl WHERE department_name = '영업팀');
INSERT INTO departmenttbl (department_name, parent_department_id, status, created_at, updated_at) VALUES
    ('인사팀', @hq, 'ACTIVE', @now, @now),
    ('재무팀', @hq, 'ACTIVE', @now, @now),
    ('백엔드팀', @dev, 'ACTIVE', @now, @now),
    ('프론트엔드팀', @dev, 'ACTIVE', @now, @now);
SET @hr = (SELECT department_id FROM departmenttbl WHERE department_name = '인사팀');
SET @fin = (SELECT department_id FROM departmenttbl WHERE department_name = '재무팀');
SET @be = (SELECT department_id FROM departmenttbl WHERE department_name = '백엔드팀');
SET @fe = (SELECT department_id FROM departmenttbl WHERE department_name = '프론트엔드팀');

-- 직원(가상 인물). 사번은 앱 규칙(CP/TC-입사연도2자리+순번3자리)을 따르고, 아래에서 순번 테이블을 맞춘다.
INSERT INTO usertbl (login_id, user_pass, user_name, employee_no, hire_date, department_id, position_id,
                     job_family, user_role, status, created_at, updated_at)
SELECT seed.login_id, @pass, seed.user_name, seed.employee_no, seed.hire_date, seed.department_id,
       (SELECT position_id FROM positiontbl WHERE position_name = seed.position_name),
       seed.job_family, 'USER', 'ACTIVE', @now, @now
FROM (
    SELECT 'kim.jihoon' AS login_id, '김지훈' AS user_name, 'CP-15001' AS employee_no, DATE '2015-03-02' AS hire_date,
           @hq AS department_id, '이사' AS position_name, 'CORPORATE' AS job_family
    UNION ALL SELECT 'choi.minjun', '최민준', 'TC-16001', DATE '2016-07-01', @dev, '이사', 'TECHNICAL'
    UNION ALL SELECT 'jung.yuna', '정유나', 'CP-18001', DATE '2018-02-01', @sales, '부장', 'CORPORATE'
    UNION ALL SELECT 'han.dohyun', '한도현', 'CP-19001', DATE '2019-04-01', @fin, '차장', 'CORPORATE'
    UNION ALL SELECT 'yoon.seoa', '윤서아', 'CP-22001', DATE '2022-09-01', @fin, '사원', 'CORPORATE'
    UNION ALL SELECT 'lim.jaewon', '임재원', 'TC-19001', DATE '2019-01-02', @fe, '과장', 'TECHNICAL'
    UNION ALL SELECT 'song.hayoon', '송하윤', 'TC-23001', DATE '2023-03-02', @fe, '사원', 'TECHNICAL'
    UNION ALL SELECT 'kang.taeyang', '강태양', 'CP-23001', DATE '2023-07-03', @sales, '대리', 'CORPORATE'
    UNION ALL SELECT 'oh.jisu', '오지수', 'CP-24001', DATE '2024-01-02', @hr, '사원', 'CORPORATE'
) AS seed
WHERE NOT EXISTS (SELECT 1 FROM usertbl existing WHERE existing.login_id = seed.login_id);

-- 기존 계정을 조직에 배치한다. 이름이 로그인 ID 그대로인 데모 계정만 사람 이름으로 바꾼다.
UPDATE usertbl u
JOIN (
    SELECT 'demo-approver' AS login_id, '박준호' AS user_name, @be AS department_id, '과장' AS position_name, 'TECHNICAL' AS job_family
    UNION ALL SELECT 'demo-delegate', '이수민', @be, '대리', 'TECHNICAL'
    UNION ALL SELECT 'demo-writer', '정하늘', @be, '사원', 'TECHNICAL'
    UNION ALL SELECT 'sideworks-hr', '인사 관리자', @hr, '부장', 'CORPORATE'
    UNION ALL SELECT 'sideworks-admin', '최고 관리자', @hq, '대표', 'CORPORATE'
) AS seed ON seed.login_id = u.login_id
SET u.department_id = seed.department_id,
    u.position_id = (SELECT position_id FROM positiontbl WHERE position_name = seed.position_name),
    u.job_family = seed.job_family,
    u.user_name = IF(u.user_name = u.login_id, seed.user_name, u.user_name),
    u.updated_at = @now;

-- 부서장은 그 부서 소속이어야 한다(DepartmentAdminService와 같은 규칙).
UPDATE departmenttbl d
JOIN (
    SELECT @hq AS department_id, 'kim.jihoon' AS login_id
    UNION ALL SELECT @dev, 'choi.minjun'
    UNION ALL SELECT @sales, 'jung.yuna'
    UNION ALL SELECT @fin, 'han.dohyun'
    UNION ALL SELECT @fe, 'lim.jaewon'
    UNION ALL SELECT @be, 'demo-approver'
    UNION ALL SELECT @hr, 'sideworks-hr'
) AS seed ON seed.department_id = d.department_id
JOIN usertbl u ON u.login_id = seed.login_id AND u.department_id = d.department_id
SET d.manager_user_id = u.user_id, d.updated_at = @now;

-- 앱이 다음 사번을 만들 때 위 사번과 겹치지 않게 순번을 맞춘다.
INSERT INTO employee_number_sequencetbl (job_family, hire_year, last_sequence)
SELECT numbered.job_family, numbered.hire_year, MAX(numbered.sequence_no)
FROM (
    SELECT job_family,
           2000 + CAST(SUBSTRING(employee_no, 4, 2) AS UNSIGNED) AS hire_year,
           CAST(SUBSTRING(employee_no, 6, 3) AS UNSIGNED) AS sequence_no
    FROM usertbl
    WHERE employee_no REGEXP '^(CP|TC)-[0-9]{5}$' AND job_family IS NOT NULL
) AS numbered
GROUP BY numbered.job_family, numbered.hire_year
ON DUPLICATE KEY UPDATE last_sequence = GREATEST(employee_number_sequencetbl.last_sequence, VALUES(last_sequence));

COMMIT;
