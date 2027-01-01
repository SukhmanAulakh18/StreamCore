import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, useParams } from "react-router";
import { api } from "@/api/client";
import type { OffsetReset } from "@/api/types";
import { ApproveProduction, ApproveSandbox } from "@/components/Approve";
import { Confirm } from "@/components/Confirm";
import { describeTarget, OffsetResetPlanTable, OffsetResetStatusBadge } from "@/components/offsetResetBits";
import { EnvBadge } from "@/components/replayBits";
import { ErrorState, Loading } from "@/components/states";
import { useAllClusters } from "@/lib/clusters";
import { fmtTime } from "@/lib/utils";
import { useCan, useWs } from "@/lib/workspace";

export function OffsetResetDetailPage() {
  const { offsetResetId = "" } = useParams();
  const ws = useWs();
  const qc = useQueryClient();
  const canOperate = useCan("operator");
  const isAdmin = useCan("admin");
  const clusters = useAllClusters(ws);
  const q = useQuery({
    queryKey: ["offset-reset", ws, offsetResetId],
    queryFn: ({ signal }) => api.getOffsetReset(ws, offsetResetId, signal),
    refetchInterval: (query) => (query.state.data?.status === "approved" ? 2000 : false),
  });
  const saved = (reset: OffsetReset) => {
    qc.setQueryData(["offset-reset", ws, offsetResetId], reset);
    void qc.invalidateQueries({ queryKey: ["offset-resets"] });
  };
  const approve = useMutation({ mutationFn: (confirmGroup?: string) => api.approveOffsetReset(ws, offsetResetId, confirmGroup), onSuccess: saved });
  const reject = useMutation({ mutationFn: () => api.rejectOffsetReset(ws, offsetResetId), onSuccess: saved });
  const cancel = useMutation({ mutationFn: () => api.cancelOffsetReset(ws, offsetResetId), onSuccess: saved });

  if (q.isPending) return <Loading label="Loading offset reset" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const reset = q.data;
  const cluster = clusters.data?.items.find((c) => c.id === reset.clusterId)?.name ?? (reset.clusterName ? `${reset.clusterName} (deleted)` : "deleted cluster");
  const pending = reset.status === "pending";

  return (
    <div className="space-y-5">
      <div>
        <nav aria-label="Breadcrumb" className="mb-1 text-sm text-muted">
          <Link to={`/w/${encodeURIComponent(ws)}/offset-resets`} className="hover:text-fg">
            Offset resets
          </Link>
          <span aria-hidden> / </span>
          <span aria-current="page" className="num">
            {reset.id.slice(0, 8)}
          </span>
        </nav>
        <div className="flex flex-wrap items-center gap-3">
          <h1 className="text-[1.55rem] leading-tight font-semibold tracking-tight">Offset reset</h1>
          <OffsetResetStatusBadge status={reset.status} />
          <EnvBadge production={reset.plan.production} />
        </div>
        <p className="mt-2 font-mono text-sm break-all">
          {cluster} / group {reset.group} / {reset.topic}: {describeTarget(reset.target)}
        </p>
        <p className="mt-1 text-sm break-words">Reason: {reset.reason}</p>
        <p className="mt-1 text-xs text-muted">
          Requested by {reset.requestedBy.displayName} at <span className="num">{fmtTime(reset.createdAt)}</span>
          {reset.approvedBy ? <>, approved by {reset.approvedBy.displayName}</> : null}
          {pending ? (
            <>
              , expires <span className="num">{fmtTime(reset.expiresAt)}</span> unless approved
            </>
          ) : null}
        </p>
      </div>

      {reset.proposedByModel ? (
        <p role="note" className="rounded-xl border border-warn/40 bg-warn-soft px-4 py-3 text-sm">
          <strong className="text-warn">Proposed by the model (unverified).</strong> A person requested it from a diagnosis. Check what is skipped or read again before approving.{" "}
          {reset.proposalReportId ? (
            <Link to={`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(reset.clusterId)}/diagnostics/${encodeURIComponent(reset.proposalReportId)}`} className="underline">
              See the diagnosis
            </Link>
          ) : null}
        </p>
      ) : null}

      {reset.error ? (
        <p role="alert" className="rounded-lg border border-danger/40 bg-danger-soft px-4 py-3 text-sm text-danger">
          {reset.error}
        </p>
      ) : null}

      <OffsetResetPlanTable plan={reset.plan} />

      {canOperate && pending && reset.plan.production ? (
        <ApproveProduction noun="offset reset" nameLabel="Consumer group id" what="consumer group id" expected={reset.group} subject="cluster" isAdmin={isAdmin} busy={approve.isPending} error={approve.error} onApprove={(t) => approve.mutate(t)} />
      ) : null}

      {canOperate && pending ? (
        <div className="flex flex-wrap items-center gap-2">
          {!reset.plan.production ? (
            <ApproveSandbox
              noun="offset reset"
              description="The group's offsets are changed at once, if it has no active members."
              busy={approve.isPending}
              error={approve.error}
              onApprove={() => approve.mutateAsync(undefined)}
            />
          ) : null}
          <Confirm label="Reject" ariaLabel="Reject this offset reset" title="Reject this offset reset?" description="Nothing is changed. It cannot be approved afterwards." confirmLabel="Reject" onConfirm={() => reject.mutateAsync()} />
          <Confirm label="Withdraw" ariaLabel="Withdraw this offset reset" title="Withdraw this offset reset?" description="Nothing is changed. It cannot be approved afterwards." confirmLabel="Withdraw" onConfirm={() => cancel.mutateAsync()} />
        </div>
      ) : null}

      <p className="rounded-lg border border-border bg-surface-2 px-4 py-3 text-sm text-muted">
        A reset is applied only while the group has no active members, and only if its committed offsets still match this plan.
      </p>
    </div>
  );
}
