# Kafka incidents

For problems a diagnosis report finds in a Kafka cluster you watch with StreamCore. These are about your cluster and your applications, not about the StreamCore host: the Compose commands in the [runbook index](README.md) do not apply here. There is one section per cause category of the diagnostics ([what they mean](../diagnostics/README.md)), and each finding links to its section.

The commands are the scripts shipped with Apache Kafka (`bin/`, without `.sh` in some distributions). Set the address once, and add `--command-config client.properties` to each command on a cluster that needs authentication:

```bash
BS=broker.example.internal:9092
```

StreamCore's diagnosis and console views only read. Everything under **Fix** is a change you make yourself: run it under your own change process, and try it outside production first.

## offline-partitions

### Symptom

One or more partitions have no leader. Producers to them fail or retry, and consumers receive nothing from them.

### Likely causes

- The brokers holding the in-sync replicas are stopped, crashed or unreachable.
- A log directory on those brokers has failed (disk error, or a full disk that stopped the broker).
- The controller is unavailable or has lost its quorum, so no new leader can be elected.

### Checks

```bash
kafka-topics.sh --bootstrap-server $BS --describe --unavailable-partitions
kafka-broker-api-versions.sh --bootstrap-server $BS | grep -E '^[^ ]+:[0-9]+ '    # brokers that answer
kafka-metadata-quorum.sh --bootstrap-server $BS describe --status                 # KRaft clusters only
kafka-log-dirs.sh --bootstrap-server $BS --describe --topic-list <topic>
```

In StreamCore, the topic's page shows each partition's leader, replicas and ISR. Compare the replica lists to find the brokers the offline partitions have in common, then read those brokers' logs and check their disks and network.

### Fix

1. Bring back the brokers that hold the last in-sync replicas: restart the process, free or replace the disk, repair the network. A leader is elected when an eligible replica returns, and no data is lost by waiting.
2. If there is no controller, restore the controller quorum (or ZooKeeper on older clusters) first.
3. Unclean leader election is a last resort. It lets an out-of-sync replica become leader, so the partition comes back at the price of permanently losing the records that replica did not have, and consumers may see offsets reused. Use it only when the in-sync replicas are gone for good, or when whoever owns the data has decided that availability matters more than those records. Do it for the affected partitions only (`kafka-leader-election.sh --election-type UNCLEAN --topic <topic> --partition <n>`), and do not switch on `unclean.leader.election.enable` as a standing setting.

### Verify

`--describe --unavailable-partitions` prints nothing, producers and consumers of the topic recover, and a new diagnosis no longer reports the finding.

## under-replicated-partitions

### Symptom

Partitions have fewer in-sync replicas than assigned replicas. The data still flows but has less redundancy. With `acks=all`, producers fail once the in-sync replicas drop below `min.insync.replicas`.

### Likely causes

- A broker is down or restarting.
- A follower cannot keep up: slow or full disk, saturated network, high CPU or long garbage collection pauses.
- A partition reassignment is in progress.
- A follower has not caught up within `replica.lag.time.max.ms`.

### Checks

```bash
kafka-topics.sh --bootstrap-server $BS --describe --under-replicated-partitions
kafka-topics.sh --bootstrap-server $BS --describe --under-min-isr-partitions
kafka-log-dirs.sh --bootstrap-server $BS --describe --broker-list <broker-id>
kafka-reassign-partitions.sh --bootstrap-server $BS --list
```

In StreamCore, the topic's page shows replicas and ISR per partition. If the missing replica is always the same broker, look at that broker: its log, disk space and latency, network and garbage collection. If it varies, look at the leaders, the network between brokers and the overall load.

### Fix

1. Restore the broker or remove the bottleneck found above. Followers rejoin the ISR by themselves once they catch up.
2. If a reassignment is saturating the cluster, set or lower its replication throttle.
3. If the brokers are healthy but overloaded, move partitions to spread leaders and replicas, with a throttle.
4. Do not lower `min.insync.replicas` or raise `replica.lag.time.max.ms` only to make the warning go away: the first weakens durability, the second hides slow followers.

Restart only one broker at a time, and not while partitions are already at or below the minimum ISR.

### Verify

`--describe --under-replicated-partitions` prints nothing, and stays that way through a period of normal load. If leadership moved, a preferred leader election (`kafka-leader-election.sh --election-type PREFERRED --all-topic-partitions`) restores the balance.

## partition-skew

### Symptom

A few partitions of a topic receive far more messages than the others. Their brokers and consumers are busier, and lag builds on those partitions while others are idle.

### Likely causes

- The message key is unevenly distributed: one customer, device or default value dominates.
- A custom partitioner, or producers that write to a fixed partition.
- Partitions were added, so keys now map differently and old data stays where it was.

### Checks

```bash
kafka-get-offsets.sh --bootstrap-server $BS --topic <topic> --time latest    # run twice, compare the growth
```

In StreamCore, the topic's page shows each partition's share of records and the partition skew. A share of all retained records can reflect old history, so compare the growth between two readings. Then look at how the producers choose keys and partitioners.

### Fix

1. Choose a key with more distinct values, or a composite key, if consumers do not need all messages of the old key in order. Ordering only holds within a partition.
2. Remove a fixed partition or a faulty custom partitioner from the producer.
3. If one key is legitimately hot, make processing of that partition faster, or handle that key on its own topic.
4. Adding partitions does not split a hot key. It also changes which partition each key goes to, which breaks ordering across the change, and partitions cannot be removed again.

### Verify

New messages are spread as expected across partitions over a representative period, and lag on the previously hot partitions drains.

## consumer-lag-growing

### Symptom

A consumer group is falling behind: its lag keeps growing while it is still committing.

### Likely causes

- Producers write faster than the group processes, after a traffic increase or a backfill.
- Processing per message got slower, often a slow database or downstream service.
- Too few consumers, or some partitions much busier than others.
- Frequent rebalances that stop processing.

### Checks

```bash
kafka-consumer-groups.sh --bootstrap-server $BS --describe --group <group>                    # lag per partition
kafka-consumer-groups.sh --bootstrap-server $BS --describe --group <group> --members --verbose
kafka-consumer-groups.sh --bootstrap-server $BS --describe --group <group> --state
```

In StreamCore, the group's page shows lag per partition, and Live shows the group's lag trend next to each topic's records per second. Compare the produce rate with the rate the committed offsets advance. In the application, measure the time spent per batch and look for errors, retries and slow calls.

### Fix

1. Fix the slow dependency or the slow code first. More consumers do not help if they all wait on the same database.
2. Scale the consumers up, to at most the number of partitions of the subscribed topics: consumers beyond that stay idle. More partitions allow more consumers but change the key to partition mapping.
3. If a batch takes too long, lower `max.poll.records`, or process records with bounded concurrency while keeping per-partition order and committing only what is done.
4. If lag is concentrated on a few partitions, see [partition-skew](#partition-skew).
5. Check that the topic's retention leaves enough time to catch up, or unread records are deleted.

Do not reset offsets to clear the lag unless losing those messages is an accepted decision.

### Verify

Committed offsets advance faster than the end offsets and the lag falls, including at peak traffic.

## stuck-consumer

### Symptom

A group has members, but commits stop advancing on partitions that receive messages.

A consumer that is slow but working can leave some partitions untouched for a while. If the owner of the partition read
more on its other partitions than was produced there, StreamCore reports the lag, not a stall.

### Likely causes

- A message that always fails to process is retried forever (a poison message).
- A processing thread is blocked on a lock or on a call without a timeout.
- The application paused the partition and did not resume it, or commits are failing.
- A single long batch: the consumer may only be slow, which looks the same over a short window.

### Checks

```bash
kafka-consumer-groups.sh --bootstrap-server $BS --describe --group <group>    # run twice: does CURRENT-OFFSET move?
```

In StreamCore, the group's page shows the committed and end offset of each partition, and the topic's event browser shows the message at the stuck offset if your role may view payloads. In the application, read the logs for repeated errors on one offset and take a thread dump of the member that owns the partition (`jstack <pid>`).

### Fix

1. Poison message: deploy a fix that handles it, or send failures to a dead letter queue after a bounded number of attempts.
2. Blocked thread: add timeouts to external calls, and restart the member to release its partitions. Restarting alone does not help if the cause is the message.
3. Skipping the message by moving the group's offset loses it for that group. Copy it elsewhere first, stop all members of the group, preview with `--dry-run`, then run `kafka-consumer-groups.sh --bootstrap-server $BS --group <group> --topic <topic>:<partition> --reset-offsets --to-offset <next-offset> --execute`.

### Verify

The committed offset of the partition advances and its lag falls.

## lag-without-members

### Symptom

Messages wait for a consumer group that has no members.

### Likely causes

- The application is stopped, scaled to zero or crash looping.
- It cannot join: wrong bootstrap address, credentials, ACLs or group id after a configuration change.
- It runs on a schedule and is between runs, or the group was retired and left its offsets behind.

### Checks

```bash
kafka-consumer-groups.sh --bootstrap-server $BS --describe --group <group> --state
kafka-consumer-groups.sh --bootstrap-server $BS --describe --group <group>
```

In StreamCore, the group's page shows its state, lag and that it has no members. Then check the deployment: replica count, restarts, recent releases, and the application log around joining the group.

### Fix

1. Start or repair the application. It resumes from the committed offsets.
2. Do not leave it stopped for long. Offsets of an empty group expire after the broker's `offsets.retention.minutes`, after which the consumer follows `auto.offset.reset` and may skip or reread data. Records older than the topic's retention are deleted whether they were read or not.
3. If the group is retired, confirm with its owner, then delete it (`kafka-consumer-groups.sh --bootstrap-server $BS --delete --group <group>`). This discards its offsets.

### Verify

The group shows members and the lag falls, or the retired group no longer exists.

## rebalancing

### Symptom

A group keeps rebalancing. Processing pauses or slows, and lag may grow.

### Likely causes

- A member takes longer than `max.poll.interval.ms` between polls and is removed.
- Members miss heartbeats for longer than `session.timeout.ms`: long garbage collection pauses, CPU starvation or network trouble.
- Members restart repeatedly: crash loop, failing health checks, rolling deploys or an autoscaler changing the count often.

### Checks

```bash
kafka-consumer-groups.sh --bootstrap-server $BS --describe --group <group> --state          # run a few times
kafka-consumer-groups.sh --bootstrap-server $BS --describe --group <group> --members --verbose
```

In StreamCore, the group's page shows its members. In the application logs, look for the reason a member left the group, restarts and long pauses. The broker's log records why each rebalance started.

### Fix

1. Stop the restarts first.
2. If processing exceeds the poll interval, lower `max.poll.records` or speed up processing. Raise `max.poll.interval.ms` if a batch legitimately takes that long, knowing that a truly stuck consumer is then detected later.
3. If heartbeats are missed, fix the pauses or the network before raising `session.timeout.ms`.
4. To avoid a rebalance on a short restart, give each instance a stable, unique `group.instance.id` (static membership).
5. To move fewer partitions per rebalance, use `CooperativeStickyAssignor` in `partition.assignment.strategy`. Switching from an eager assignor takes the two rolling restarts described in the Kafka upgrade notes.

Groups using the newer consumer protocol (`group.protocol=consumer`) take the session and heartbeat timeouts and the assignor from the brokers, not from those client settings.

### Verify

The group stays `Stable` across repeated checks and through a deploy, and lag falls.

## unassigned-partitions

### Symptom

A stable group has committed offsets for partitions that no member owns, so nothing reads them.

### Likely causes

- The running application no longer subscribes to that topic, and its old offsets remain.
- Members of one group subscribe to different topics, for example during a partial deploy, or a subscription pattern misses the topic.
- A member assigns partitions by hand and left some out.
- A custom assignor is faulty.
- Partitions were added and the group has not yet refreshed its metadata.

### Checks

```bash
kafka-consumer-groups.sh --bootstrap-server $BS --describe --group <group>                    # rows without a CONSUMER-ID
kafka-consumer-groups.sh --bootstrap-server $BS --describe --group <group> --members --verbose
```

In StreamCore, the group's page lists each member's assignments next to the committed offsets. Compare them with the topics the application is meant to read.

### Fix

1. If the topic should be read, fix the subscription or assignment and deploy it to every member.
2. If the topic was dropped on purpose, the offsets expire on their own, or delete them with `kafka-consumer-groups.sh --bootstrap-server $BS --group <group> --topic <topic> --delete-offsets`.
3. After adding partitions, wait for the metadata refresh (`metadata.max.age.ms`) or restart the members one at a time.

### Verify

Every partition that should be read has an owner, and its committed offset advances.

## dlq-inflow

### Symptom

Messages are arriving in a dead letter queue, or waiting in it.

### Likely causes

- A producer changed the message format or sends invalid data.
- A consumer release rejects messages it used to accept.
- A dependency outage made processing fail until the retries ran out.
- Old messages that were never handled or cleaned up.

### Checks

```bash
kafka-get-offsets.sh --bootstrap-server $BS --topic <dlq-topic> --time latest    # run twice: is it still growing?
```

In StreamCore, the DLQs tab lists dead letter queues and their sizes, and the event browser of the topic shows each record's error class and original topic where the headers carry them. Match the time of the first failure with releases and incidents of producers, consumers and dependencies.

### Fix

1. Fix the cause first, or replayed messages return to the queue.
2. Then replay the messages that should be processed. In StreamCore, an operator can plan a replay back to the original topic: the plan is a dry run, and writing needs approval. Consumers must tolerate duplicates and reordering.
3. Messages that are invalid and will never be processed stay for the record until retention removes them.

Payloads can hold personal data: copy them out of the cluster only if your data rules allow it.

### Verify

The queue's end offset stops growing, and replayed messages are processed without returning.
