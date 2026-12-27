package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayRepository.Candidate;
import io.github.sukhmanaulakh18.streamcore.controlplane.replay.ReplayWorker;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

/** Two workers on one database: a job starts once, and one target cluster has one running job at a time. */
class ReplayTwoWorkersTest extends ReplayTestBase {

    private static final int RECORDS = 60;

    @Autowired
    ReplayWorker first;

    @Autowired
    ApplicationContext context;

    private ReplayWorker second;

    @BeforeEach
    void twoStoppedWorkersAndSlowClaims() {
        second = context.getAutowireCapableBeanFactory().createBean(ReplayWorker.class);
        second.start(); // gives it its worker identity
        second.halt();
        first.halt();
        // keeps the claiming transaction open long enough for the other worker's claim to overlap it
        sql("""
                create function public.test_slow_claim() returns trigger language plpgsql as
                $$ begin perform pg_sleep(0.3); return new; end $$""");
        sql("""
                create trigger test_slow_claim before update on replay_jobs for each row
                when (old.status = 'approved' and new.status = 'running') execute function public.test_slow_claim()""");
    }

    @AfterEach
    void restore() {
        second.halt();
        sql("drop trigger if exists test_slow_claim on replay_jobs");
        sql("drop function if exists public.test_slow_claim()");
        first.start();
    }

    @Test
    void twoWorkersClaimingDifferentJobsForOneTargetAtOnceGetOnlyOne() throws Exception {
        List<String> jobs = approvedJobs(2);
        UUID ws = workspaceId("local");
        CyclicBarrier together = new CyclicBarrier(2);
        List<CompletableFuture<Boolean>> claims = new ArrayList<>();
        ReplayWorker[] workers = {first, second};
        for (int i = 0; i < 2; i++) {
            ReplayWorker w = workers[i];
            Candidate c = new Candidate(UUID.fromString(jobs.get(i)), ws);
            claims.add(CompletableFuture.supplyAsync(() -> {
                try {
                    together.await(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                Optional<?> claimed = ReflectionTestUtils.invokeMethod(w, "claim", c);
                return claimed.isPresent();
            }));
        }
        assertThat(List.of(claims.get(0).get(30, TimeUnit.SECONDS), claims.get(1).get(30, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(true, false);
        finish(jobs);
    }

    @Test
    void severalJobsOnOneTargetEachStartOnceAndNeverOverlap() {
        List<String> jobs = approvedJobs(5);
        first.start();
        second.start();
        int mostAtOnce = 0;
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (!jobs.stream().allMatch(id -> "succeeded".equals(job(id).get("status").asString()))) {
            assertThat(System.nanoTime()).as("all jobs finish").isLessThan(deadline);
            int running = ownerTx(workspaceId("local"), j -> j.sql("""
                    select count(*) from replay_jobs where status = 'running' and lease_until >= now()""")
                    .query(Integer.class).single());
            mostAtOnce = Math.max(mostAtOnce, running);
        }
        assertThat(mostAtOnce).as("jobs running at once on the one target").isEqualTo(1);
        for (String id : jobs) {
            assertThat(actions(id)).containsOnlyOnce("replay.started").doesNotContain("replay.resumed");
        }
    }

    /** Approved jobs that all write to one cluster, one after another in about half a second each. */
    private List<String> approvedJobs(int count) {
        String src = newTopic("two-src", 1);
        String dst = newTopic("two-dst", 1);
        KafkaFixture.produceNumbered(src, RECORDS);
        String cluster = registerSandboxKafka();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String id = planned(localOwner(), body(cluster, src, 0, RECORDS - 1, null, cluster, dst,
                    opts("recordsPerSecond", 100)));
            Response r = post(REPLAYS + "/" + id + "/approve", "{}");
            assertThat(r.status()).as(r.body()).isEqualTo(200);
            ids.add(id);
        }
        return ids;
    }

    private void finish(List<String> jobs) {
        first.start();
        jobs.forEach(id -> awaitStatus(id, Duration.ofSeconds(60), "succeeded", "failed"));
        first.halt();
    }

    private static void sql(String statement) {
        ownerTx(workspaceId("local"), j -> j.sql(statement).update());
    }
}
