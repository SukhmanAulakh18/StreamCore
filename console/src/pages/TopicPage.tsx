import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, useParams } from "react-router";
import { useCan, useWs } from "@/lib/workspace";
import { api } from "@/api/client";
import type { DlqSource } from "@/api/types";
import { DlqLatest } from "@/components/DlqLatest";
import { EventBrowser } from "@/components/EventBrowser";
import { FormError } from "@/components/form";
import { Bar, Stat, StatStrip } from "@/components/Bars";
import { IconBack } from "@/components/icons";
import { ErrorState, Loading } from "@/components/states";
import { Button } from "@/components/ui/button";
import { Badge } from "@/components/ui/badge";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtInt } from "@/lib/utils";

/** DLQ state comes from TopicDetail.dlq (contract 0.5.1). */
function DlqStatus({ ws, clusterId, topic, dlq }: { ws: string; clusterId: string; topic: string; dlq: DlqSource }) {
  const admin = useCan("admin");
  const qc = useQueryClient();
  const set = useMutation({
    mutationFn: (dlq: boolean | null) => api.putTopicSettings(ws, clusterId, topic, { dlq }),
    onSuccess: async () => {
      await qc.invalidateQueries({ queryKey: ["topic", ws, clusterId, topic] });
      await qc.invalidateQueries({ queryKey: ["topics"] });
      await qc.invalidateQueries({ queryKey: ["dlqs"] });
    },
  });
  return (
    <>
      {dlq !== "no" ? (
        <Badge tone="danger" dot>
          DLQ ({dlq === "marked" ? "marked" : "by name"})
        </Badge>
      ) : null}
      {admin ? (
        <div className="basis-full">
          <div className="flex flex-wrap items-center gap-2" role="group" aria-label="Dead letter queue setting">
            <span className="text-sm text-muted">Dead letter queue:</span>
            <Button size="sm" disabled={set.isPending || dlq === "marked"} onClick={() => set.mutate(true)}>
              Mark as DLQ
            </Button>
            <Button size="sm" disabled={set.isPending} onClick={() => set.mutate(false)}>
              Mark as not a DLQ
            </Button>
            <Button size="sm" disabled={set.isPending} onClick={() => set.mutate(null)}>
              Use naming convention
            </Button>
          </div>
          <p className="mt-1 text-xs text-muted">Saved in StreamCore only; Kafka is not changed.</p>
          <FormError error={set.error} />
        </div>
      ) : null}
    </>
  );
}

export function TopicPage() {
  const { clusterId = "", topic = "" } = useParams();
  const ws = useWs();
  const q = useQuery({ queryKey: ["topic", ws, clusterId, topic], queryFn: ({ signal }) => api.getTopic(ws, clusterId, topic, signal) });
  if (q.isPending) return <Loading label="Loading topic" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const t = q.data;
  const configs = Object.entries(t.configs).sort(([a], [b]) => a.localeCompare(b));
  const list = (xs: number[]) => (xs.length ? xs.join(", ") : "–");
  const sizes = t.partitions.map((p) => Math.max(0, p.endOffset - p.startOffset));
  const total = sizes.reduce((a, b) => a + b, 0);
  const maxSize = Math.max(0, ...sizes);
  const mean = sizes.length ? total / sizes.length : 0;
  // Skew: how much larger the biggest partition is than the average one (1.0x is perfectly even).
  const skew = mean > 0 ? maxSize / mean : 1;
  const underRep = t.partitions.filter((p) => p.inSyncReplicas.length < p.replicas.length).length;
  return (
    <div>
      <Link to={`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(clusterId)}/topics`} className="inline-flex items-center gap-1.5 text-sm text-muted hover:text-fg">
        <IconBack className="size-3.5" />
        All topics
      </Link>
      <div className="mt-2 mb-5 flex flex-wrap items-center gap-3">
        <h2 className="font-mono text-xl font-semibold tracking-tight break-all">{t.name}</h2>
        {t.internal ? <Badge>internal</Badge> : null}
        <DlqStatus ws={ws} clusterId={clusterId} topic={t.name} dlq={t.dlq} />
      </div>

      <StatStrip className="mb-6">
        <Stat label="Partitions">{fmtInt(t.partitions.length)}</Stat>
        <Stat label="Records (end - start)">{fmtInt(total)}</Stat>
        <Stat label="Partition skew" tone={skew >= 1.5 ? "warn" : undefined}>
          {skew.toFixed(2)}x
        </Stat>
        <Stat label="Under-replicated" tone={underRep > 0 ? "warn" : "ok"}>
          {fmtInt(underRep)}
        </Stat>
      </StatStrip>

      {t.dlq !== "no" ? <DlqLatest ws={ws} clusterId={clusterId} topic={t.name} partitions={t.partitions} /> : null}

      <h3 className="mb-2 text-sm font-semibold">
        Partitions <span className="num font-normal text-muted">({t.partitions.length})</span>
      </h3>
      <Table>
        <THead>
          <TR>
            <TH className="text-right">Partition</TH>
            <TH className="text-right">Leader</TH>
            <TH>Replicas</TH>
            <TH>ISR</TH>
            <TH className="text-right">Start</TH>
            <TH className="text-right">End</TH>
            <TH className="w-48">Share of records</TH>
          </TR>
        </THead>
        <TBody>
          {t.partitions.map((p, idx) => (
            <TR key={p.partition}>
              <TD className="num text-right">{p.partition}</TD>
              <TD className="num text-right">{p.leader ?? <span className="text-danger">none</span>}</TD>
              <TD className="num">{list(p.replicas)}</TD>
              <TD className={`num ${p.inSyncReplicas.length < p.replicas.length ? "text-warn" : ""}`}>{list(p.inSyncReplicas)}</TD>
              <TD className="num text-right">{fmtInt(p.startOffset)}</TD>
              <TD className="num text-right">{fmtInt(p.endOffset)}</TD>
              <TD>
                <div className="flex items-center gap-2" title={`${fmtInt(sizes[idx] ?? 0)} records`}>
                  <Bar value={sizes[idx] ?? 0} max={maxSize} tone={mean > 0 && (sizes[idx] ?? 0) >= mean * 1.5 ? "warn" : "accent"} />
                  <span className="num w-10 shrink-0 text-right text-xs text-muted">{total > 0 ? `${(((sizes[idx] ?? 0) / total) * 100).toFixed(0)}%` : "–"}</span>
                </div>
              </TD>
            </TR>
          ))}
        </TBody>
      </Table>

      <h3 className="mt-8 mb-2 text-sm font-semibold">Non-default configuration</h3>
      {configs.length === 0 ? (
        <p className="text-sm text-muted">All settings use the broker defaults.</p>
      ) : (
        <Table>
          <THead>
            <TR>
              <TH>Setting</TH>
              <TH>Value</TH>
            </TR>
          </THead>
          <TBody>
            {configs.map(([k, v]) => (
              <TR key={k}>
                <TD className="font-mono text-xs">{k}</TD>
                <TD className="font-mono text-xs break-all">{v}</TD>
              </TR>
            ))}
          </TBody>
        </Table>
      )}

      {t.partitions.length > 0 ? <EventBrowser ws={ws} clusterId={clusterId} topic={t.name} partitions={t.partitions} /> : null}
    </div>
  );
}
