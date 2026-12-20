package com.example.sideworks;

import com.example.sideworks.approval.entity.Approval;
import com.example.sideworks.approval.entity.ApprovalDocumentType;
import com.example.sideworks.approval.entity.ApprovalLine;
import com.example.sideworks.approval.entity.ApprovalLineStatus;
import com.example.sideworks.approval.entity.ApprovalStatus;
import com.example.sideworks.approval.repository.ApprovalDocumentTypeRepository;
import com.example.sideworks.approval.repository.ApprovalLineRepository;
import com.example.sideworks.approval.repository.ApprovalRepository;
import com.example.sideworks.leave.dto.LeaveRequestDocumentInput;
import com.example.sideworks.leave.entity.AnnualLeaveBalance;
import com.example.sideworks.leave.entity.LeavePeriod;
import com.example.sideworks.leave.repository.AnnualLeaveBalanceRepository;
import com.example.sideworks.leave.service.LeaveRequestService;
import com.example.sideworks.support.MySqlTestcontainersConfig;
import com.example.sideworks.user.entity.User;
import com.example.sideworks.user.entity.UserRole;
import com.example.sideworks.user.entity.UserStatus;
import com.example.sideworks.user.repository.UserRepository;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import com.example.sideworks.auth.jwt.JwtTokenProvider;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "SIDEWORKS_APPROVAL_LOAD", matches = "true")
@Import({MySqlTestcontainersConfig.class, ApprovalLoadTest.FixedClockConfig.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.cors.allowed-origins=http://localhost:5173"
})
class ApprovalLoadTest {
    private static final LocalDate WORK_DAY = LocalDate.of(2026, 12, 21);

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClockConfig {
        @Bean
        @Primary
        Clock loadClock() {
            return Clock.fixed(Instant.parse("2026-12-21T00:00:00Z"), ZoneId.of("Asia/Seoul"));
        }
    }
    @DynamicPropertySource
    static void testSigningKey(DynamicPropertyRegistry registry) {
        String key = java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID();
        registry.add("jwt.secret", () -> key);
    }

    @LocalServerPort int port;
    @Autowired TransactionTemplate transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ApprovalDocumentTypeRepository types;
    @Autowired ApprovalRepository approvals;
    @Autowired ApprovalLineRepository lines;
    @Autowired JwtTokenProvider tokens;
    @Autowired HikariDataSource pool;
    @Autowired ObjectMapper json;
    @Autowired AnnualLeaveBalanceRepository balances;
    @Autowired LeaveRequestService leaveRequests;
    private final ConnectionMetrics connectionMetrics = new ConnectionMetrics();

    @Test
    void approveDocumentsUnderLoad() throws Exception {
        pool.setMetricsTrackerFactory((poolName, stats) -> connectionMetrics);
        User writer = createUser("load-writer");
        User actor = createUser("load-actor");
        var type = types.save(ApprovalDocumentType.createGeneral("LOAD_GENERAL", "Load", null, null, 1));
        runBatch(writer, actor, type, "warmup", 5, 300, false, 0);
        if ("follow-up".equals(System.getenv("SIDEWORKS_APPROVAL_LOAD_SUITE"))) {
            runAdditionalScenarios(writer, actor, type);
            return;
        }
        for (int round = 1; round <= 3; round++) {
            for (int vus : new int[]{1, 10, 30, 50, 100}) {
                runBatch(writer, actor, type, "distinct-" + round, vus, 300, false, 0);
            }
            runBatch(writer, actor, type, "burst-distinct-" + round, 100, 100, false, 0);
            runBatch(writer, actor, type, "burst-shared-" + round, 100, 100, true, 0);
        }
        for (int round = 1; round <= 2; round++) {
            runBatch(writer, actor, type, "steady-" + round, 100, 3_000, false, 100);
        }
    }

    private void runBatch(User writer, User actor, ApprovalDocumentType type,
                          String label, int vus, int requests, boolean shared, int rate) throws Exception {
        var ids = createApprovals(writer, actor, type, shared ? 1 : requests);
        runMeasured(label, vus, requests, ids.size(), rate, ids, token(actor), List.of());
        ids.forEach(this::assertApproved);
    }

    private List<Long> createApprovals(User writer, User actor, ApprovalDocumentType type, int count) {
        return transactions.execute(status -> {
            var batch = new ArrayList<Long>();
            for (int i = 0; i < count; i++) {
                Approval doc = approvals.save(Approval.createDraft(writer, "Load", "Body", type));
                doc.submit(LocalDateTime.now());
                lines.save(ApprovalLine.create(doc, actor, 1, ApprovalLineStatus.PENDING));
                batch.add(doc.getApprovalId());
            }
            return batch;
        });
    }

    private String token(User actor) {
        return tokens.createAccessToken(actor.getUserId(), actor.getLoginId(), UserRole.USER);
    }

    private int runMeasured(String label, int vus, int requests, int successes, int rate,
                             List<Long> ids, String token, List<HttpRequest> plan) throws Exception {
        String script = Files.readString(Path.of("load/approval.js"))
                .replace("__IDS__", ids.toString()).replace("__PORT__", Integer.toString(port))
                .replace("__VUS__", Integer.toString(vus)).replace("__COUNT__", Integer.toString(requests))
                .replace("__LABEL__", label).replace("__RATE__", Integer.toString(rate))
                .replace("__SUCCESSES__", Integer.toString(successes))
                .replace("__PLAN__", json.writeValueAsString(plan))
                .replace("__JWT__", token);
        Map<String, Long> lockBefore = lockCounters();
        long acquisitionsBefore = connectionMetrics.acquisitions.sum();
        long nanosBefore = connectionMetrics.nanos.sum();
        long timeoutsBefore = connectionMetrics.timeouts.sum();
        long usageBefore = connectionMetrics.usageMillis.sum();
        long returnsBefore = connectionMetrics.returns.sum();
        var result = runK6(script);
        long acquisitions = connectionMetrics.acquisitions.sum() - acquisitionsBefore;
        long nanos = connectionMetrics.nanos.sum() - nanosBefore;
        long timeouts = connectionMetrics.timeouts.sum() - timeoutsBefore;
        long returns = connectionMetrics.returns.sum() - returnsBefore;
        long usage = connectionMetrics.usageMillis.sum() - usageBefore;
        Map<String, Long> lockAfter = lockCounters();
        assertThat(acquisitions).isPositive();
        System.out.printf(Locale.ROOT,
                "LOAD_DB %s poolSize=%d acquisitions=%d acquireTotalMs=%.3f acquireAvgMs=%.3f poolTimeouts=%d rowLockWaits=%d rowLockMs=%d usageAvgMs=%.3f%n",
                label, pool.getMaximumPoolSize(), acquisitions, nanos / 1_000_000.0,
                nanos / 1_000_000.0 / acquisitions, timeouts,
                lockAfter.get("Innodb_row_lock_waits") - lockBefore.get("Innodb_row_lock_waits"),
                lockAfter.get("Innodb_row_lock_time") - lockBefore.get("Innodb_row_lock_time"),
                returns == 0 ? 0.0 : (double) usage / returns);
        assertThat(result.exitCode()).as("k6 thresholds for %s at %d VUs", label, vus).isZero();
        return result.approved();
    }

    private void assertApproved(Long id) {
        assertThat(approvals.findById(id).orElseThrow().getApprovalStatus()).isEqualTo(ApprovalStatus.APPROVED);
        assertThat(jdbc.queryForObject("select count(*) from approval_historytbl where approval_id = ? and action_type = 'APPROVED'",
                Integer.class, id)).isEqualTo(1);
    }

    private record HttpRequest(String path, String token, int successStatus) {}

    private void runAdditionalScenarios(User writer, User actor, ApprovalDocumentType type) throws Exception {
        int round = 0;
        for (int size : new int[]{10, 20, 20, 10, 10, 20}) {
            resizeAndWarmPool(size);
            runBatch(writer, actor, type, "pool-" + size + "-run-" + ++round, 100, 600, false, 0);
        }
        resizeAndWarmPool(10);
        for (int i = 1; i <= 3; i++) {
            Long id = createApprovals(writer, actor, type, 1).getFirst();
            var approve = new HttpRequest("/api/approvals/" + id + "/approve", token(actor), 204);
            var cancel = new HttpRequest("/api/approvals/" + id + "/cancel", token(writer), 204);
            runMeasured("approve-cancel-" + i, 2, 2, 1, 0, List.of(id), "",
                    i % 2 == 0 ? List.of(cancel, approve) : List.of(approve, cancel));
            var state = approvals.findById(id).orElseThrow().getApprovalStatus();
            assertThat(state).isIn(ApprovalStatus.APPROVED, ApprovalStatus.CANCELED);
            assertThat(jdbc.queryForList("""
                    select action_type from approval_historytbl
                    where approval_id = ? and action_type in ('APPROVED', 'CANCELED')
                    """, String.class, id)).containsExactly(state.name());
            System.out.printf("LOAD_INVARIANT approve-cancel-%d winner=%s%n", i, state);
        }
        installWorkPolicy();
        approveLeaveForSameOwner(actor);
        new LockStrategyExperiment(jdbc, transactions).run();
        checkInEmployees("attendance-burst", 1_000, 0);
        checkInEmployees("attendance-paced", 100, 100);
    }

    private void resizeAndWarmPool(int size) throws Exception {
        pool.setMinimumIdle(0);
        pool.setMaximumPoolSize(size);
        pool.getHikariPoolMXBean().softEvictConnections();
        var borrowed = new ArrayList<Connection>();
        try {
            for (int i = 0; i < size; i++) {
                borrowed.add(pool.getConnection());
            }
        } finally {
            for (Connection connection : borrowed) {
                connection.close();
            }
        }
    }

    private void installWorkPolicy() {
        jdbc.update("""
                insert into work_policytbl
                (policy_name, work_start_time, work_end_time, break_start_time, break_end_time,
                 late_grace_minutes, effective_from, status, created_at, updated_at)
                values ('Load test', '09:00:00', '18:00:00', '12:00:00', '13:00:00', 0, ?, 'ACTIVE', now(), now())
                """, WORK_DAY);
        Long policy = jdbc.queryForObject("select work_policy_id from work_policytbl where policy_name = 'Load test'", Long.class);
        for (DayOfWeek day : DayOfWeek.values()) {
            jdbc.update("""
                    insert into work_policy_daytbl (work_policy_id, day_of_week, is_working, created_at, updated_at)
                    values (?, ?, ?, now(), now())
                    """, policy, day.name(), day.getValue() <= 5);
        }
    }

    private void approveLeaveForSameOwner(User actor) throws Exception {
        jdbc.update("""
                insert into approval_document_typetbl
                (type_code, type_name, behavior_type, is_system, active, sort_order, version, created_at, updated_at)
                values ('LEAVE_REQUEST', 'Leave', 'LEAVE_REQUEST', 1, 1, 1, 0, now(), now())
                """);
        User owner = createUser("load-leave-owner");
        User otherActor = createUser("load-leave-approver");
        var balance = balances.save(AnnualLeaveBalance.grant(owner, WORK_DAY.getYear(), new BigDecimal("2.0")));
        Long first = submitLeave(owner, actor, WORK_DAY.plusDays(1));
        Long second = submitLeave(owner, otherActor, WORK_DAY.plusDays(2));
        runMeasured("same-owner-leave", 2, 2, 2, 0, List.of(first, second), "", List.of(
                new HttpRequest("/api/approvals/" + first + "/approve", token(actor), 204),
                new HttpRequest("/api/approvals/" + second + "/approve", token(otherActor), 204)));
        assertApproved(first);
        assertApproved(second);
        Long balanceId = balance.getAnnualLeaveBalanceId();
        assertThat(balances.findById(balanceId).orElseThrow().getRemainingDays()).isEqualByComparingTo("0.0");
        assertThat(jdbc.queryForList("""
                select balance_after from annual_leave_historytbl
                where balance_id = ? and action_type = 'USE' order by annual_leave_history_id
                """, BigDecimal.class, balanceId)).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("1.0"), BigDecimal.ZERO);
        System.out.println("LOAD_INVARIANT same-owner-leave remainingDays=0 useHistory=2");
    }

    private Long submitLeave(User owner, User approver, LocalDate date) {
        return leaveRequests.submit(owner.getLoginId(), new LeaveRequestDocumentInput(
                date, date, LeavePeriod.FULL, "Load test", approver.getUserId()), List.of());
    }

    private void checkInEmployees(String label, int vus, int rate) throws Exception {
        String prefix = "load-" + label + "-";
        var plan = transactions.execute(status -> {
            var requests = new ArrayList<HttpRequest>();
            for (int i = 0; i < 1_000; i++) {
                var employee = createUser(prefix + i);
                requests.add(new HttpRequest("/api/attendances/check-in", token(employee), 201));
            }
            return requests;
        });
        int successful = runMeasured(label, vus, 1_000, 1_000, rate, List.of(), "", plan);
        assertThat(jdbc.queryForObject("""
                select count(distinct a.user_id) from attendancetbl a join usertbl u on u.user_id = a.user_id
                where a.attendance_date = ? and a.check_in_at is not null and u.login_id like ?
                """, Integer.class, WORK_DAY, prefix + "%")).isEqualTo(successful);
        System.out.printf("LOAD_INVARIANT %s distinctEmployees=%d%n", label, successful);
    }

    private Map<String, Long> lockCounters() {
        return jdbc.query("show global status where Variable_name in ('Innodb_row_lock_waits', 'Innodb_row_lock_time')",
                rs -> {
                    var counters = new java.util.HashMap<String, Long>();
                    while (rs.next()) {
                        counters.put(rs.getString(1), rs.getLong(2));
                    }
                    return counters;
                });
    }

    private static class ConnectionMetrics implements IMetricsTracker {
        final LongAdder acquisitions = new LongAdder();
        final LongAdder nanos = new LongAdder();
        final LongAdder timeouts = new LongAdder();
        final LongAdder usageMillis = new LongAdder();
        final LongAdder returns = new LongAdder();

        @Override
        public void recordConnectionAcquiredNanos(long elapsedNanos) {
            acquisitions.increment();
            nanos.add(elapsedNanos);
        }

        @Override
        public void recordConnectionTimeout() {
            timeouts.increment();
        }

        @Override
        public void recordConnectionUsageMillis(long elapsedMillis) {
            usageMillis.add(elapsedMillis);
            returns.increment();
        }
    }

    private record K6Result(int exitCode, int approved) {}

    private K6Result runK6(String script) throws Exception {
        Process process = new ProcessBuilder("docker", "run", "--rm", "-i",
                "grafana/k6@sha256:3d8e5c7f1d53ec59408c2ffbd9943602a0985ffcbd4a2430ec00f3ffca89796e",
                "run", "--quiet", "--no-usage-report", "-").redirectErrorStream(true).start();
        try {
            try (var stdin = process.getOutputStream()) {
                stdin.write(script.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            var output = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                    process.inputReader().lines()
                            .filter(line -> line.startsWith("LOAD_RESULT ") || line.contains("LOAD_HTTP_ERROR "))
                            .toList());
            assertThat(process.waitFor(150, TimeUnit.SECONDS)).isTrue();
            var records = output.get(5, TimeUnit.SECONDS);
            records.forEach(System.out::println);
            String summary = records.stream().filter(line -> line.startsWith("LOAD_RESULT ")).findFirst()
                    .orElseThrow(() -> new IllegalStateException("k6 did not produce LOAD_RESULT, exit=" + process.exitValue()));
            return new K6Result(process.exitValue(), json.readTree(summary.substring("LOAD_RESULT ".length())).get("approved").asInt());
        } finally {
            process.destroyForcibly();
        }
    }

    private User createUser(String login) {
        return users.save(User.create(login, "test-only", login, null, null, login, null,
                LocalDate.of(2025, 1, 1), null, null, UserRole.USER, UserStatus.ACTIVE));
    }
}
