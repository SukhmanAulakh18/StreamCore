import { useInfiniteQuery } from "@tanstack/react-query";
import { Link } from "react-router";
import { api } from "@/api/client";
import { LabStatusBadge } from "@/components/labBits";
import { EmptyState, ErrorState, Loading, PageHeader } from "@/components/states";
import { Button } from "@/components/ui/button";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { useAllClusters } from "@/lib/clusters";
import { fmtTime } from "@/lib/utils";
import { useWs } from "@/lib/workspace";

export function LabRunsPage() {
  const ws = useWs();
  const clusters = useAllClusters(ws);
  const q = useInfiniteQuery({
    queryKey: ["lab-runs", ws],
    queryFn: ({ pageParam, signal }) => api.listLabRuns(ws, pageParam ? { cursor: pageParam } : {}, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  const base = `/w/${encodeURIComponent(ws)}/lab`;
  return (
    <div>
      <PageHeader title="Lab runs" sub="Newest first.">
        <Button asChild>
          <Link to={base}>Experiments</Link>
        </Button>
      </PageHeader>
      {q.isPending ? (
        <Loading label="Loading runs" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title="No runs yet">Pick an experiment on the Lab page and run it against a sandbox cluster.</EmptyState>
      ) : (
        <>
          <Table>
            <THead>
              <TR>
                <TH>Status</TH>
                <TH>Experiment</TH>
                <TH>Cluster</TH>
                <TH>Seeded bugs</TH>
                <TH>Started by</TH>
                <TH>Started</TH>
              </TR>
            </THead>
            <TBody>
              {items.map((r) => (
                <TR key={r.id}>
                  <TD>
                    <Link to={`${base}/runs/${encodeURIComponent(r.id)}`} aria-label={`Open run ${r.id}`}>
                      <LabStatusBadge status={r.status} />
                    </Link>
                    {r.status === "failed" && r.sampleBugs.length > 0 ? <span className="ml-2 text-xs whitespace-nowrap text-muted">as expected</span> : null}
                  </TD>
                  <TD className="font-mono text-xs">{r.experiment}</TD>
                  <TD>{clusters.data?.items.find((c) => c.id === r.clusterId)?.name ?? r.clusterId.slice(0, 8)}</TD>
                  <TD className="font-mono text-xs">{r.sampleBugs.length ? r.sampleBugs.join(", ") : <span className="text-muted">none</span>}</TD>
                  <TD>{r.startedBy.displayName}</TD>
                  <TD className="num whitespace-nowrap text-muted">{fmtTime(r.startedAt)}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
          {q.hasNextPage ? (
            <div className="mt-3">
              <Button disabled={q.isFetchingNextPage} onClick={() => void q.fetchNextPage()}>
                {q.isFetchingNextPage ? "Loading…" : "Load more"}
              </Button>
            </div>
          ) : null}
        </>
      )}
    </div>
  );
}
