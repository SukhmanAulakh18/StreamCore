import { useQuery } from "@tanstack/react-query";
import { Link, useParams } from "react-router";
import { api } from "@/api/client";
import { EmptyState, ErrorState, Loading } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtInt } from "@/lib/utils";
import { useWs } from "@/lib/workspace";

export function DlqsPage() {
  const { clusterId = "" } = useParams();
  const ws = useWs();
  const q = useQuery({ queryKey: ["dlqs", ws, clusterId], queryFn: ({ signal }) => api.listDlqs(ws, clusterId, signal) });
  if (q.isPending) return <Loading label="Loading dead letter queues" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const items = q.data.items;
  return (
    <div>
      <p className="mb-3 text-sm text-muted">
        Topics treated as dead letter queues: marked by an admin, or matched by name (<code className="font-mono">*.dlq</code>, <code className="font-mono">*-dlq</code>, <code className="font-mono">*.DLT</code>, <code className="font-mono">*-dlt</code>). Open one to see why its events failed.
      </p>
      {items.length === 0 ? (
        <EmptyState title="No dead letter queues on this cluster">An admin can mark any topic as a DLQ from its page. Topics named like *.dlq are found automatically.</EmptyState>
      ) : (
        <Table>
          <THead>
            <TR>
              <TH>Topic</TH>
              <TH>Source</TH>
              <TH className="text-right">Partitions</TH>
              <TH className="text-right">Messages</TH>
            </TR>
          </THead>
          <TBody>
            {items.map((t) => (
              <TR key={t.name}>
                <TD className="font-mono">
                  <Link to={`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(clusterId)}/topics/${encodeURIComponent(t.name)}`} className="font-medium text-accent underline-offset-4 hover:underline">
                    {t.name}
                  </Link>
                </TD>
                <TD>
                  <Badge tone={t.dlq === "marked" ? "accent" : "neutral"}>{t.dlq}</Badge>
                </TD>
                <TD className="num text-right">{fmtInt(t.partitionCount)}</TD>
                <TD className="num text-right">{fmtInt(t.messageCount)}</TD>
              </TR>
            ))}
          </TBody>
        </Table>
      )}
    </div>
  );
}
