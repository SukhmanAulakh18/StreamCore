import { useInfiniteQuery, useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router";
import { useWs } from "@/lib/workspace";
import { api } from "@/api/client";
import { CreateTopicDialog, useCanCreateTopic } from "@/components/CreateTopicDialog";
import { EmptyState, ErrorState, Loading } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtInt } from "@/lib/utils";
import { useDebounced } from "@/lib/useDebounced";

export function TopicsPage() {
  const { clusterId = "" } = useParams();
  const ws = useWs();
  const navigate = useNavigate();
  const [creating, setCreating] = useState(false);
  const cluster = useQuery({ queryKey: ["cluster", ws, clusterId], queryFn: ({ signal }) => api.getCluster(ws, clusterId, signal) });
  const canCreate = useCanCreateTopic(cluster.data);
  const [search, setSearch] = useState("");
  const [internal, setInternal] = useState(false);
  const qDebounced = useDebounced(search.trim(), 300);
  const q = useInfiniteQuery({
    queryKey: ["topics", ws, clusterId, qDebounced, internal],
    queryFn: ({ pageParam, signal }) =>
      api.listTopics(ws, clusterId, { q: qDebounced, includeInternal: internal || undefined, cursor: pageParam || undefined }, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  return (
    <div>
      <div className="mb-4 flex flex-wrap items-center gap-4">
        <div className="w-72">
          <Input type="search" aria-label="Search topics by name" placeholder="Search topics" value={search} onChange={(e) => setSearch(e.target.value)} />
        </div>
        <label className="flex cursor-pointer items-center gap-2 text-sm">
          <input type="checkbox" className="h-4 w-4 accent-[var(--accent)]" checked={internal} onChange={(e) => setInternal(e.target.checked)} />
          Show internal topics
        </label>
        {canCreate ? (
          <Button className="ml-auto" onClick={() => setCreating(true)}>
            Create topic
          </Button>
        ) : null}
      </div>
      {q.isPending ? (
        <Loading label="Loading topics" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title={qDebounced ? "No topics match this search" : "No topics on this cluster"}>
          {qDebounced ? "Try a shorter name, or show internal topics." : "Topics appear here once they exist on the cluster."}
        </EmptyState>
      ) : (
        <>
          <Table>
            <THead>
              <TR>
                <TH>Topic</TH>
                <TH className="text-right">Partitions</TH>
                <TH className="text-right">Replication</TH>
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
                    {t.internal ? <Badge className="ml-2">internal</Badge> : null}
                    {t.dlq !== "no" ? <Badge tone="danger" className="ml-2">DLQ</Badge> : null}
                  </TD>
                  <TD className="num text-right">{fmtInt(t.partitionCount)}</TD>
                  <TD className="num text-right">{fmtInt(t.replicationFactor)}</TD>
                  <TD className="num text-right">{fmtInt(t.messageCount)}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
          <p className="mt-2 text-xs text-muted">Messages is end offset minus start offset; an upper bound for compacted or transactional topics.</p>
          {q.hasNextPage ? (
            <div className="mt-3">
              <Button disabled={q.isFetchingNextPage} onClick={() => void q.fetchNextPage()}>
                {q.isFetchingNextPage ? "Loading…" : "Load more"}
              </Button>
            </div>
          ) : null}
        </>
      )}
      {cluster.data ? (
        <CreateTopicDialog
          ws={ws}
          cluster={cluster.data}
          open={creating}
          onClose={() => setCreating(false)}
          onCreated={(name) => navigate(`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(clusterId)}/topics/${encodeURIComponent(name)}`)}
        />
      ) : null}
    </div>
  );
}
