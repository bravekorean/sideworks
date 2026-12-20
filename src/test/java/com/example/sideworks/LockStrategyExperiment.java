package com.example.sideworks;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Isolated comparison of one state transition and one history insert on MySQL. */
final class LockStrategyExperiment {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    LockStrategyExperiment(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    void run() throws Exception {
        jdbc.execute("""
                create table load_lock_document (id int primary key, status varchar(16) not null, version int not null)
                engine=InnoDB
                """);
        jdbc.execute("create table load_lock_history (document_id int primary key) engine=InnoDB");
        for (int round = 1; round <= 3; round++) {
            Strategy[] order = round == 2
                    ? new Strategy[]{Strategy.OPTIMISTIC, Strategy.PESSIMISTIC}
                    : Strategy.values();
            for (Strategy strategy : order) {
                runBatch(round, strategy, 300, 300);
                runBatch(round, strategy, 1, 100);
            }
        }
    }

    private void runBatch(int round, Strategy strategy, int documents, int requests) throws Exception {
        jdbc.update("delete from load_lock_history");
        jdbc.update("delete from load_lock_document");
        var fixtures = new ArrayList<Object[]>();
        for (int id = 1; id <= documents; id++) {
            fixtures.add(new Object[]{id});
        }
        jdbc.batchUpdate("insert into load_lock_document values (?, 'PENDING', 0)", fixtures);
        var start = new CountDownLatch(1);
        var jobs = new ArrayList<Future<Sample>>();
        long elapsed;
        var samples = new ArrayList<Sample>();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < requests; i++) {
                int id = i % documents + 1;
                jobs.add(workers.submit(() -> {
                    start.await();
                    long began = System.nanoTime();
                    Outcome result = transactions.execute(status -> decide(id, strategy));
                    return new Sample(result, (System.nanoTime() - began) / 1_000_000.0);
                }));
            }
            long began = System.nanoTime();
            start.countDown();
            for (var job : jobs) {
                samples.add(job.get(30, TimeUnit.SECONDS));
            }
            elapsed = System.nanoTime() - began;
        }

        assertThat(samples.stream().filter(s -> s.outcome() == Outcome.APPROVED).count()).isEqualTo(documents);
        assertThat(jdbc.queryForObject("select count(*) from load_lock_history", Integer.class)).isEqualTo(documents);
        assertThat(jdbc.queryForObject("""
                select count(*) from load_lock_document where status = 'APPROVED' and version = 1
                """, Integer.class)).isEqualTo(documents);
        var sorted = samples.stream().map(Sample::ms).sorted().toList();
        long conflicts = samples.stream().filter(s -> s.outcome() == Outcome.VERSION_CONFLICT).count();
        System.out.printf(Locale.ROOT,
                "LOAD_LOCK round=%d strategy=%s docs=%d requests=%d rps=%.1f p95Ms=%.1f approved=%d versionConflicts=%d alreadyDecided=%d%n",
                round, strategy, documents, requests, requests * 1_000_000_000.0 / elapsed,
                sorted.get((int) Math.ceil(requests * .95) - 1), documents, conflicts,
                requests - documents - conflicts);
    }

    private Outcome decide(int id, Strategy strategy) {
        String lockingClause = strategy == Strategy.PESSIMISTIC ? " for update" : "";
        var document = jdbc.queryForObject(
                "select status, version from load_lock_document where id = ?" + lockingClause,
                (rs, row) -> new Snapshot(rs.getString(1), rs.getInt(2)), id);
        if (!"PENDING".equals(document.status())) {
            return Outcome.ALREADY_DECIDED;
        }
        int changed = strategy == Strategy.OPTIMISTIC
                ? jdbc.update("update load_lock_document set status = 'APPROVED', version = version + 1 where id = ? and version = ?",
                        id, document.version())
                : jdbc.update("update load_lock_document set status = 'APPROVED', version = version + 1 where id = ?", id);
        if (changed == 0) {
            return Outcome.VERSION_CONFLICT;
        }
        jdbc.update("insert into load_lock_history values (?)", id);
        return Outcome.APPROVED;
    }

    private enum Strategy { PESSIMISTIC, OPTIMISTIC }
    private enum Outcome { APPROVED, ALREADY_DECIDED, VERSION_CONFLICT }
    private record Snapshot(String status, int version) {}
    private record Sample(Outcome outcome, double ms) {}
}
