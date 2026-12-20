package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Helpers shared by the replay tests: topics, plan bodies, polling a job until it reaches a status. */
abstract class ReplayTestBase extends IntegrationTestBase {

    protected static final String REPLAYS = "/api/v1/workspaces/local/replays";

    protected static String newTopic(String prefix, int partitions) {
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        KafkaFixture.createTopic(name, partitions);
        return name;
    }

    protected static Map<String, Object> body(String srcCluster, String srcTopic, long from, long to, String filter,
            String tgtCluster, String tgtTopic, Map<String, Object> options) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("clusterId", srcCluster);
        source.put("topic", srcTopic);
        source.put("partition", 0);
        source.put("fromOffset", from);
        source.put("toOffset", to);
        if (filter != null) {
            source.put("filter", filter);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", source);
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("clusterId", tgtCluster);
        target.put("topic", tgtTopic);
        out.put("target", target);
        if (options != null) {
            out.put("options", options);
        }
        return out;
    }

    protected static Response plan(Client c, String key, Map<String, Object> body) {
        return c.send("POST", REPLAYS, JSON.writeValueAsString(body), Map.of("Idempotency-Key", key));
    }

    protected static String newKey() {
        return "key-" + UUID.randomUUID();
    }

    /** Plans and returns the job id, failing the test unless the plan is created. */
    protected String planned(Client c, Map<String, Object> body) {
        Response r = plan(c, newKey(), body);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asString();
    }

    protected JsonNode job(String id) {
        Response r = get(REPLAYS + "/" + id);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    protected JsonNode awaitStatus(String id, Duration timeout, String... statuses) {
        Set<String> wanted = Set.of(statuses);
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            last = job(id);
            if (wanted.contains(last.get("status").asString())) {
                return last;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("job " + id + " did not reach " + wanted + " in " + timeout + "; last: " + last);
    }

    /** The audit actions recorded for one replay job (target = job id), oldest first. */
    protected static List<String> actions(String jobId) {
        return ownerTx(workspaceId("local"), j -> j.sql("select action from audit_events where target = :t order by id")
                .param("t", jobId).query(String.class).list());
    }

    @SuppressWarnings("unchecked")
    protected static Map<String, Object> withTargetPartition(Map<String, Object> body, int partition) {
        ((Map<String, Object>) body.get("target")).put("partition", partition);
        return body;
    }

    protected static Map<String, Object> opts(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }
}
