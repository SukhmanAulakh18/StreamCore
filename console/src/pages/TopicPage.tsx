import { useQuery } from "@tanstack/react-query";
import { Link, useParams } from "react-router";
import { useWs } from "@/lib/workspace";
import { api } from "@/api/client";
import { EventBrowser } from "@/components/EventBrowser";
import { ErrorState, Loading } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtInt } from "@/lib/utils";

export function TopicPage() {
  const { clusterId = "", topic = "" } = useParams();
  const ws = useWs();
  const q = useQuery({ queryKey: ["topic", ws, clusterId, topic], queryFn: ({ signal }) => api.getTopic(ws, clusterId, topic, signal) });
  if (q.isPending) return <Loading label="Loading topic" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const t = q.data;
  const configs = Object.entries(t.configs).sort(([a], [b]) => a.localeCompare(b));
  const list = (xs: number[]) => (xs.length ? xs.join(", ") : "–");
  return (
    <div>
      <Link to={`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(clusterId)}/topics`} className="text-sm text-muted hover:text-fg">
        ← All topics
      </Link>
      <div className="mt-1 mb-4 flex flex-wrap items-baseline gap-3">
        <h2 className="font-mono text-lg font-semibold break-all">{t.name}</h2>
        {t.internal ? <Badge>internal</Badge> : null}
      </div>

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
          </TR>
        </THead>
        <TBody>
          {t.partitions.map((p) => (
            <TR key={p.partition}>
              <TD className="num text-right">{p.partition}</TD>
              <TD className="num text-right">{p.leader ?? <span className="text-danger">none</span>}</TD>
              <TD className="num">{list(p.replicas)}</TD>
              <TD className={`num ${p.inSyncReplicas.length < p.replicas.length ? "text-warn" : ""}`}>{list(p.inSyncReplicas)}</TD>
              <TD className="num text-right">{fmtInt(p.startOffset)}</TD>
              <TD className="num text-right">{fmtInt(p.endOffset)}</TD>
            </TR>
          ))}
        </TBody>
      </Table>

      <h3 className="mt-6 mb-2 text-sm font-semibold">Non-default configuration</h3>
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
