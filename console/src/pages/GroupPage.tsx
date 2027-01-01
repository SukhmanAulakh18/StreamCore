import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { OffsetResetDialog } from "@/components/OffsetResetDialog";
import { Button } from "@/components/ui/button";
import { Link, useParams } from "react-router";
import { useCan, useWs } from "@/lib/workspace";
import { api } from "@/api/client";
import { Bar, Stat, StatStrip } from "@/components/Bars";
import { IconBack } from "@/components/icons";
import { EmptyState, ErrorState, Loading } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtInt } from "@/lib/utils";
import { stateTone } from "./GroupsPage";

export function GroupPage() {
  const { clusterId = "", groupId = "" } = useParams();
  const ws = useWs();
  const canOperate = useCan("operator");
  const [resetting, setResetting] = useState(false);
  const q = useQuery({ queryKey: ["group", ws, clusterId, groupId], queryFn: ({ signal }) => api.getGroup(ws, clusterId, groupId, signal) });
  if (q.isPending) return <Loading label="Loading group" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const g = q.data;
  const partitions = [...g.partitions].sort((a, b) => b.lag - a.lag || a.topic.localeCompare(b.topic) || a.partition - b.partition);
  const maxLag = Math.max(0, ...partitions.map((p) => p.lag));
  return (
    <div className="space-y-6">
      <div>
        <Link to={`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(clusterId)}/groups`} className="text-sm text-muted inline-flex items-center gap-1.5 hover:text-fg">
          <IconBack className="size-3.5" />
          All groups
        </Link>
        <div className="mt-2 flex flex-wrap items-center gap-3">
          <h2 className="font-mono text-xl font-semibold tracking-tight">{g.groupId}</h2>
          <Badge tone={stateTone(g.state)} dot>
            {g.state}
          </Badge>
          <span className="text-sm text-muted">
            Total lag <span className="num font-semibold text-fg">{fmtInt(g.totalLag)}</span>
          </span>
          {canOperate && g.partitions.length > 0 ? (
            <Button className="ml-auto" onClick={() => setResetting(true)}>
              Reset offsets
            </Button>
          ) : null}
        </div>
      </div>

      {resetting ? <OffsetResetDialog ws={ws} clusterId={clusterId} group={g} open onClose={() => setResetting(false)} /> : null}
      <StatStrip>
        <Stat label="Members">{fmtInt(g.members.length)}</Stat>
        <Stat label="Partitions assigned">{fmtInt(g.partitions.length)}</Stat>
        <Stat label="Total lag" tone={g.totalLag > 0 ? "warn" : "ok"}>
          {fmtInt(g.totalLag)}
        </Stat>
        <Stat label="Highest-lag partition">{partitions[0] && partitions[0].lag > 0 ? `${partitions[0].topic}-${partitions[0].partition}` : "–"}</Stat>
      </StatStrip>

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
                <TH className="w-64 text-right">Lag</TH>
              </TR>
            </THead>
            <TBody>
              {partitions.map((p) => (
                <TR key={`${p.topic}/${p.partition}`}>
                  <TD className="font-mono">{p.topic}</TD>
                  <TD className="num text-right">{p.partition}</TD>
                  <TD className="num text-right">{fmtInt(p.committedOffset)}</TD>
                  <TD className="num text-right">{fmtInt(p.endOffset)}</TD>
                  <TD>
                    <div className="flex items-center justify-end gap-3">
                      <Bar value={p.lag} max={maxLag} tone={p.lag > 0 && p.lag >= maxLag * 0.6 ? "danger" : "warn"} className="max-w-32" />
                      <span className={`num w-16 text-right ${p.lag > 0 ? "font-semibold text-warn" : "text-muted"}`}>{fmtInt(p.lag)}</span>
                    </div>
                  </TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </section>
    </div>
  );
}
