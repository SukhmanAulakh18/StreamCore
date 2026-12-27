# Write path: bounded queue and group commit

Every produce goes through a per-partition `PartitionWriter` (see [ADR-0012](../adr/0012-bounded-queues-and-group-commit.md)).

1. The caller validates the record (value present, encoded size within `maxRecordBytes`) on its own thread. Invalid input never reaches the writer.
2. `submit` reserves the record's encoded bytes from a budget of `maxQueuedBytesPerPartition`. If the budget is exhausted the request is rejected immediately with `BrokerOverloadedException` (retriable: back off and retry).
3. One writer thread per partition takes the oldest request, then adds further queued requests while the batch stays within `maxBatchBytes`, and appends them all with one `Log.append` call. Under `EVERY_APPEND` that is one fsync for the whole batch (group commit).
4. Each request's future completes with the offset of its first record. Bytes are released only after the append finished, so a batch being written still counts against the budget.

Ordering: requests are appended in the order they were accepted. Offsets within a partition stay monotonic.

Failure: if an append throws anything (an `Error` included; a `VirtualMachineError` is rethrown after failing the requests), the partition fails stop. The failed batch and everything queued complete with `PartitionUnavailableException`, and later produces are rejected the same way until the broker restarts and recovery runs. After a failed fsync the page cache state is unknown (PostgreSQL "fsyncgate", 2018), so carrying on could acknowledge data that is not durable.

The log itself fails stop too: once any write, roll or fsync in `Log.append` or `Log.flush` has failed, the log refuses appends, reads, retention and truncation until it is reopened. A batch can span segments, so part of it may already be on disk past the published end offset; appending again could overlap it and leave a log that cannot be opened. Reopening recovers from disk: a torn tail is truncated, and whole records of the failed batch may be kept (they were never acknowledged).

Shutdown: `Broker.close()` lets accepted requests finish, then stops the writers, then closes the logs. Writer threads are never interrupted, because an interrupt closes the file channel being written.

APIs: `produce` blocks until durable; `produceAsync` returns a future. `produceBatch` is submitted as one request and its total encoded size must not exceed `maxBatchBytes`.
