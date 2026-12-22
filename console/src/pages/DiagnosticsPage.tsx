import { useInfiniteQuery, useMutation, useQueryClient } from "@tanstack/react-query";
import { Link, useParams } from "react-router";
import { api } from "@/api/client";
import { DIAGNOSTIC_POLL_MS, DiagnosticStatusBadge, SeverityCounts } from "@/components/diagnosticsBits";
import { FormError } from "@/components/form";
import { EmptyState, ErrorState, Loading } from "@/components/states";
import { Button } from "@/components/ui/button";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtRelative, fmtTime } from "@/lib/utils";
import { useCan, useWs } from "@/lib/workspace";

export function DiagnosticsPage() {
  const { clusterId = "" } = useParams();
  const ws = useWs();
  const qc = useQueryClient();
  const canRun = useCan("operator");
  const key = ["diagnostics", ws, clusterId];
  const q = useInfiniteQuery({
    queryKey: key,
    queryFn: ({ pageParam, signal }) => api.listDiagnostics(ws, clusterId, pageParam ? { cursor: pageParam } : {}, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
    refetchInterval: (query) => (query.state.data?.pages.some((p) => p.items.some((r) => r.status === "RUNNING")) ? DIAGNOSTIC_POLL_MS : false),
  });
  // Also refreshed after a refusal: a 409 means a report is running that this list may not show yet.
  const start = useMutation({
    mutationFn: () => api.startDiagnostics(ws, clusterId),
    onSettled: () => qc.invalidateQueries({ queryKey: key }),
  });
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  const base = `/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(clusterId)}/diagnostics`;
  return (
    <div>
      <div className="mb-4 flex flex-wrap items-end justify-between gap-3">
        <div>
          <h2 className="text-lg font-semibold tracking-tight">Diagnostics</h2>
          <p className="mt-1 text-sm text-muted">Two read-only samples of the cluster, checked by deterministic rules. No message contents are read.</p>
        </div>
        <div className="flex flex-col items-end gap-1">
          <Button
            variant="primary"
            disabled={!canRun || start.isPending}
            aria-describedby={canRun ? undefined : "run-diagnosis-why"}
            onClick={() => start.mutate()}
          >
            {start.isPending ? "Starting…" : "Run diagnosis"}
          </Button>
          {canRun ? null : (
            <p id="run-diagnosis-why" className="text-xs text-muted">
              Running a diagnosis needs the operator role or above.
            </p>
          )}
        </div>
      </div>
      {start.isError ? (
        <div className="mb-3">
          <FormError error={start.error} />
        </div>
      ) : null}
      {q.isPending ? (
        <Loading label="Loading diagnostic reports" />
      ) : q.isError && !q.data ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title="No diagnoses yet">
          A diagnosis samples broker, topic and consumer group metadata twice, a few seconds apart, and checks for problems such as offline partitions, growing lag or stuck consumers.
        </EmptyState>
      ) : (
        <>
          <Table aria-label="Diagnostic reports">
            <THead>
              <TR>
                <TH>Started</TH>
                <TH>Status</TH>
                <TH>Findings</TH>
                <TH>Started by</TH>
                <TH>Report</TH>
              </TR>
            </THead>
            <TBody>
              {items.map((r) => (
                <TR key={r.id}>
                  <TD className="num whitespace-nowrap text-muted">
                    <time dateTime={r.startedAt} title={fmtTime(r.startedAt)}>
                      {fmtRelative(r.startedAt)}
                    </time>
                  </TD>
                  <TD>
                    <DiagnosticStatusBadge status={r.status} />
                  </TD>
                  <TD>{r.status === "DONE" ? <SeverityCounts counts={r.counts} /> : <span className="text-muted">–</span>}</TD>
                  <TD>{r.startedBy}</TD>
                  <TD>
                    <Link
                      to={`${base}/${encodeURIComponent(r.id)}`}
                      aria-label={`Open report from ${fmtTime(r.startedAt)}`}
                      className="font-medium text-accent underline-offset-4 hover:underline"
                    >
                      Open
                    </Link>
                  </TD>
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
