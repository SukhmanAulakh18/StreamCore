import { useInfiniteQuery } from "@tanstack/react-query";
import { useState } from "react";
import { Link } from "react-router";
import { api } from "@/api/client";
import type { OffsetResetStatus } from "@/api/types";
import { describeTarget, OFFSET_RESET_STATUSES, OffsetResetStatusBadge } from "@/components/offsetResetBits";
import { EnvBadge } from "@/components/replayBits";
import { EmptyState, ErrorState, Loading, PageHeader } from "@/components/states";
import { Button } from "@/components/ui/button";
import { Select } from "@/components/ui/select";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { useAllClusters } from "@/lib/clusters";
import { fmtInt, fmtTime } from "@/lib/utils";
import { useWs } from "@/lib/workspace";

export function OffsetResetsPage() {
  const ws = useWs();
  const [status, setStatus] = useState<"" | OffsetResetStatus>("");
  const clusters = useAllClusters(ws);
  const q = useInfiniteQuery({
    queryKey: ["offset-resets", ws, status],
    queryFn: ({ pageParam, signal }) => api.listOffsetResets(ws, { ...(status ? { status } : {}), ...(pageParam ? { cursor: pageParam } : {}) }, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  return (
    <div>
      <PageHeader title="Offset resets" sub="Move where a consumer group reads from. Every reset is planned, approved and audited. Start one from a consumer group's page.">
        <Select
          label="Filter by status"
          value={status}
          onValueChange={(v) => setStatus(v as "" | OffsetResetStatus)}
          options={[{ value: "", label: "All statuses" }, ...OFFSET_RESET_STATUSES.map((s) => ({ value: s, label: s }))]}
        />
      </PageHeader>
      {q.isPending ? (
        <Loading label="Loading offset resets" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title={status ? `No ${status} offset resets` : "No offset resets yet"}>Open a consumer group and choose Reset offsets.</EmptyState>
      ) : (
        <>
          <Table>
            <THead>
              <TR>
                <TH>Status</TH>
                <TH>Group and topic</TH>
                <TH>Target</TH>
                <TH className="text-right">Skipped</TH>
                <TH className="text-right">Read again</TH>
                <TH>Requested by</TH>
                <TH>Created</TH>
              </TR>
            </THead>
            <TBody>
              {items.map((r) => (
                <TR key={r.id}>
                  <TD>
                    <Link to={`/w/${encodeURIComponent(ws)}/offset-resets/${encodeURIComponent(r.id)}`} className="font-medium text-accent underline-offset-4 hover:underline" aria-label={`Open offset reset ${r.id}`}>
                      <OffsetResetStatusBadge status={r.status} />
                    </Link>
                  </TD>
                  <TD className="font-mono text-xs">
                    <span className="break-all">
                      {clusters.data?.items.find((c) => c.id === r.clusterId)?.name ?? (r.clusterName ? `${r.clusterName} (deleted)` : "deleted cluster")} / {r.group} / {r.topic}
                    </span>{" "}
                    <EnvBadge production={r.plan.production} />
                  </TD>
                  <TD className="text-xs">{describeTarget(r.target)}</TD>
                  <TD className="num text-right">{fmtInt(r.plan.skipped)}</TD>
                  <TD className="num text-right">{fmtInt(r.plan.reread)}</TD>
                  <TD>{r.requestedBy.displayName}</TD>
                  <TD className="num whitespace-nowrap text-muted">{fmtTime(r.createdAt)}</TD>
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
