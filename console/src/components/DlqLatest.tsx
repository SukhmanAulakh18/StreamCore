import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { api } from "@/api/client";
import type { KafkaEvent, PartitionInfo } from "@/api/types";
import { EventDetails } from "@/components/EventBrowser";
import { ReplayDialog, type ReplayPrefill } from "@/components/ReplayDialog";
import { EmptyState, ErrorState, Loading } from "@/components/states";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtTime } from "@/lib/utils";
import { useCan } from "@/lib/workspace";

const SHOWN = 20;
/** One browse request is made per partition, so this bounds them. */
const MAX_PARTITIONS = 24;

/** The newest dead-lettered events of all partitions with why they failed, so nobody has to pick a partition first. */
export function DlqLatest({ ws, clusterId, topic, partitions }: { ws: string; clusterId: string; topic: string; partitions: PartitionInfo[] }) {
  const withRecords = partitions.filter((p) => p.endOffset > p.startOffset);
  const read = withRecords.slice(0, MAX_PARTITIONS).map((p) => p.partition);
  const [open, setOpen] = useState<KafkaEvent | null>(null);
  const [replay, setReplay] = useState<ReplayPrefill | null>(null);
  const canReplay = useCan("operator");
  const q = useQuery({
    queryKey: ["events", ws, clusterId, topic, "latest", read],
    queryFn: async ({ signal }) => {
      const pages = await Promise.all(read.map((partition) => api.browseEvents(ws, clusterId, topic, { partition, fromEnd: SHOWN, limit: SHOWN }, signal)));
      return pages
        .flatMap((p) => p.items)
        .sort((a, b) => Date.parse(b.timestamp) - Date.parse(a.timestamp) || b.offset - a.offset)
        .slice(0, SHOWN);
    },
  });

  const prefill = (e: KafkaEvent): ReplayPrefill => ({ clusterId, topic, partition: e.partition, from: e.offset, to: e.offset });
  const replayEvent = (e: KafkaEvent) => {
    setOpen(null);
    setReplay(prefill(e));
  };
  const replayOriginal = (e: KafkaEvent) => {
    setOpen(null);
    setReplay({ ...prefill(e), targetClusterId: clusterId, targetTopic: e.dlq?.originalTopic ?? "" });
  };

  return (
    <section className="mb-8" aria-label="Latest failed events">
      <h3 className="mb-1 text-sm font-semibold">Latest failed events</h3>
      <p className="mb-2 text-sm text-muted">
        Newest first, across {withRecords.length > MAX_PARTITIONS ? `the first ${MAX_PARTITIONS} partitions with records` : "all partitions"}. Open one for its value and headers.
      </p>
      {q.isPending ? (
        <Loading label="Reading failed events" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : q.data.length === 0 ? (
        <EmptyState title="No events in this dead letter queue" />
      ) : (
        <Table>
          <THead>
            <TR>
              <TH>Why it failed</TH>
              <TH>Time</TH>
              <TH>Partition / offset</TH>
              <TH>Original topic</TH>
            </TR>
          </THead>
          <TBody>
            {q.data.map((e) => (
              <TR key={`${e.partition}-${e.offset}`}>
                <TD className="min-w-48 font-mono text-xs break-words">
                  {e.redacted ? (
                    <span className="text-muted italic">Hidden for your role</span>
                  ) : e.dlq?.exceptionMessage || e.dlq?.exceptionClass ? (
                    <>
                      {e.dlq.exceptionMessage ? <span className="block">{e.dlq.exceptionMessage}</span> : null}
                      {e.dlq.exceptionClass ? <span className="block text-muted">{e.dlq.exceptionClass.split(".").pop()}</span> : null}
                    </>
                  ) : (
                    <span className="text-muted">No failure headers</span>
                  )}
                </TD>
                <TD className="num whitespace-nowrap text-muted">{fmtTime(e.timestamp)}</TD>
                <TD className="num whitespace-nowrap">
                  <button type="button" className="cursor-pointer text-accent underline-offset-2 hover:underline" onClick={() => setOpen(e)} aria-label={`Open failed event at partition ${e.partition} offset ${e.offset}`}>
                    {e.partition} / {e.offset}
                  </button>
                </TD>
                <TD className="font-mono text-xs">{e.dlq?.originalTopic ?? "–"}</TD>
              </TR>
            ))}
          </TBody>
        </Table>
      )}
      <EventDetails event={open} onClose={() => setOpen(null)} {...(canReplay ? { onReplay: replayEvent, onReplayOriginal: replayOriginal } : {})} />
      <ReplayDialog ws={ws} prefill={replay} onClose={() => setReplay(null)} />
    </section>
  );
}
