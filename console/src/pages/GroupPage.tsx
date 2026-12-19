import { useQuery } from "@tanstack/react-query";
import { Link, useParams } from "react-router";
import { useWs } from "@/lib/workspace";
import { api } from "@/api/client";
import { EmptyState, ErrorState, Loading } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtInt } from "@/lib/utils";
import { stateTone } from "./GroupsPage";

export function GroupPage() {
  const { clusterId = "", groupId = "" } = useParams();
  const ws = useWs();
  const q = useQuery({ queryKey: ["group", ws, clusterId, groupId], queryFn: ({ signal }) => api.getGroup(ws, clusterId, groupId, signal) });
  if (q.isPending) return <Loading label="Loading group" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const g = q.data;
  const partitions = [...g.partitions].sort((a, b) => b.lag - a.lag || a.topic.localeCompare(b.topic) || a.partition - b.partition);
  return (
    <div className="space-y-6">
      <div>
        <Link to={`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(clusterId)}/groups`} className="text-sm text-muted hover:text-fg">
          ← All groups
        </Link>
        <div className="mt-1 flex flex-wrap items-baseline gap-3">
          <h2 className="font-mono text-lg font-semibold">{g.groupId}</h2>
          <Badge tone={stateTone(g.state)}>{g.state}</Badge>
          <span className="text-sm text-muted">
            Total lag <span className="num text-fg">{fmtInt(g.totalLag)}</span>
          </span>
        </div>
      </div>

      <section aria-labelledby="members-h">
        <h3 id="members-h" className="mb-2 text-sm font-semibold">
          Members <span className="num font-normal text-muted">({g.members.length})</span>
        </h3>
        {g.members.length === 0 ? (
          <EmptyState title="No active members">The group has committed offsets but no connected consumers.</EmptyState>
        ) : (
          <Table>
            <THead>
              <TR>
                <TH>Member</TH>
                <TH>Client</TH>
                <TH>Host</TH>
                <TH>Assignments</TH>
              </TR>
            </THead>
            <TBody>
              {g.members.map((m) => (
                <TR key={m.memberId}>
                  <TD className="font-mono break-all">{m.memberId}</TD>
                  <TD className="font-mono">{m.clientId}</TD>
                  <TD className="num">{m.host}</TD>
                  <TD className="font-mono text-xs">
                    {m.assignments.length === 0 ? (
                      <span className="text-muted">none</span>
                    ) : (
                      m.assignments.map((a) => `${a.topic}-${a.partition}`).join(", ")
                    )}
                  </TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </section>

      <section aria-labelledby="lag-h">
        <h3 id="lag-h" className="mb-2 text-sm font-semibold">
          Partition lag <span className="font-normal text-muted">(highest first)</span>
        </h3>
        {partitions.length === 0 ? (
          <EmptyState title="No committed offsets" />
        ) : (
          <Table>
            <THead>
              <TR>
                <TH>Topic</TH>
                <TH className="text-right">Partition</TH>
                <TH className="text-right">Committed</TH>
                <TH className="text-right">End</TH>
                <TH className="text-right">Lag</TH>
              </TR>
            </THead>
            <TBody>
              {partitions.map((p) => (
                <TR key={`${p.topic}/${p.partition}`}>
                  <TD className="font-mono">{p.topic}</TD>
                  <TD className="num text-right">{p.partition}</TD>
                  <TD className="num text-right">{fmtInt(p.committedOffset)}</TD>
                  <TD className="num text-right">{fmtInt(p.endOffset)}</TD>
                  <TD className={`num text-right ${p.lag > 0 ? "font-semibold text-warn" : ""}`}>{fmtInt(p.lag)}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </section>
    </div>
  );
}
