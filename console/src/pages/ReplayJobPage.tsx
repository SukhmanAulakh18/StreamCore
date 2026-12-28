import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useId, useState } from "react";
import { Link, useParams } from "react-router";
import { api } from "@/api/client";
import type { ReplayJob } from "@/api/types";
import { IconShield } from "@/components/icons";
import { Confirm } from "@/components/Confirm";
import { FormError } from "@/components/form";
import { ReplayPlanView } from "@/components/ReplayPlanView";
import { isActiveReplay, ReplayStatusBadge } from "@/components/replayBits";
import { ErrorState, Loading } from "@/components/states";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { useAllClusters } from "@/lib/clusters";
import { fmtInt, fmtTime } from "@/lib/utils";
import { useCan, useWs } from "@/lib/workspace";

function Progress({ job }: { job: ReplayJob }) {
  const total = job.plan.records;
  const done = Math.min(job.recordsDone, total);
  const pct = total > 0 ? Math.round((done / total) * 100) : 0;
  return (
    <section aria-label="Progress" className="card p-5">
      <div className="mb-1 flex items-baseline justify-between text-sm">
        <span>
          <span className="num font-semibold">{fmtInt(job.recordsDone)}</span> of <span className="num">{fmtInt(total)}</span> records written
        </span>
        <span className="num text-muted">{pct}%</span>
      </div>
      <div role="progressbar" aria-label="Replay progress" aria-valuemin={0} aria-valuemax={total} aria-valuenow={done} className="h-2 overflow-hidden rounded-full bg-surface-3">
        <div className="h-full rounded-full bg-accent transition-[width] duration-500" style={{ width: `${pct}%` }} />
      </div>
      {job.lastSourceOffset !== null ? <p className="num mt-1 text-xs text-muted">Last source offset checkpointed: {fmtInt(job.lastSourceOffset)}</p> : null}
    </section>
  );
}

function ApproveSandbox({ busy, error, onApprove }: { busy: boolean; error: unknown; onApprove: () => Promise<unknown> }) {
  const [open, setOpen] = useState(false);
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <Button variant="primary">Approve…</Button>
      </DialogTrigger>
      <DialogContent>
        <DialogTitle>Approve this replay?</DialogTitle>
        <DialogDescription>The target is a sandbox cluster. The records in the plan will be written to it once approved.</DialogDescription>
        <div className="mt-3">
          <FormError error={error} />
        </div>
        <DialogFooter>
          <DialogClose asChild>
            <Button>Cancel</Button>
          </DialogClose>
          <Button
            variant="primary"
            disabled={busy}
            onClick={() =>
              void onApprove().then(
                () => setOpen(false),
                () => undefined,
              )
            }
          >
            {busy ? "Approving…" : "Approve"}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function ApproveProduction({ job, isAdmin, busy, error, onApprove }: { job: ReplayJob; isAdmin: boolean; busy: boolean; error: unknown; onApprove: (confirmTopic: string) => void }) {
  const [typed, setTyped] = useState("");
  const id = useId();
  const match = typed === job.target.topic; // case-sensitive, exact
  return (
    <div className="rounded-xl border-2 border-danger bg-surface p-5">
      <h3 className="flex items-center gap-2 text-base font-semibold text-danger">
        <IconShield className="size-4" />
        Approve production replay
      </h3>
      {isAdmin ? (
        <p className="mt-1 text-sm">
          To confirm, type the target topic name <code className="font-mono font-semibold">{job.target.topic}</code> exactly.
        </p>
      ) : (
        <p className="mt-1 text-sm text-muted">The target is a production cluster. Only workspace admins can approve a production replay: ask an admin to open this page and approve it.</p>
      )}
      <label htmlFor={id} className="mt-3 mb-1 block text-sm font-medium">
        Target topic name
      </label>
      <Input id={id} className="max-w-md font-mono" value={typed} disabled={!isAdmin} autoComplete="off" spellCheck={false} onChange={(e) => setTyped(e.target.value)} />
      <div className="mt-3 flex items-center gap-3">
        <Button variant="danger" disabled={!isAdmin || !match || busy} onClick={() => onApprove(typed)}>
          {busy ? "Approving…" : "Approve production replay"}
        </Button>
      </div>
      <div className="mt-2">
        <FormError error={error} />
      </div>
    </div>
  );
}

export function ReplayJobPage() {
  const { replayId = "" } = useParams();
  const ws = useWs();
  const qc = useQueryClient();
  const canOperate = useCan("operator");
  const isAdmin = useCan("admin");
  const clusters = useAllClusters(ws);
  const q = useQuery({
    queryKey: ["replay", ws, replayId],
    queryFn: ({ signal }) => api.getReplay(ws, replayId, signal),
    refetchInterval: (query) => (isActiveReplay(query.state.data?.status) ? 2000 : false),
  });
  const saved = (job: ReplayJob) => {
    qc.setQueryData(["replay", ws, replayId], job);
    void qc.invalidateQueries({ queryKey: ["replays"] });
  };
  const approve = useMutation({ mutationFn: (confirmTopic?: string) => api.approveReplay(ws, replayId, confirmTopic), onSuccess: saved });
  const reject = useMutation({ mutationFn: () => api.rejectReplay(ws, replayId), onSuccess: saved });
  const cancel = useMutation({ mutationFn: () => api.cancelReplay(ws, replayId), onSuccess: saved });

  const back = `/w/${encodeURIComponent(ws)}/replays`;
  if (q.isPending) return <Loading label="Loading replay" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const job = q.data;
  const name = (end: { clusterId: string; clusterName?: string }) =>
    clusters.data?.items.find((c) => c.id === end.clusterId)?.name ?? (end.clusterName ? `${end.clusterName} (deleted)` : "deleted cluster");
  const showProgress = job.status !== "planned" && job.status !== "rejected" && job.status !== "expired";

  return (
    <div className="space-y-5">
      <div>
        <nav aria-label="Breadcrumb" className="mb-1 text-sm text-muted">
          <Link to={back} className="hover:text-fg">
            Replays
          </Link>
          <span aria-hidden> / </span>
          <span aria-current="page" className="num">
            {job.id.slice(0, 8)}
          </span>
        </nav>
        <div className="flex flex-wrap items-center gap-3">
          <h1 className="text-[1.55rem] leading-tight font-semibold tracking-tight">Replay</h1>
          <ReplayStatusBadge status={job.status} />
        </div>
        <p className="mt-2 flex flex-wrap items-center gap-x-1 text-sm">
          <span className="rounded-md bg-surface-2 px-2 py-0.5 font-mono text-[0.8rem] ring-1 ring-border ring-inset">
            {name(job.source)} / {job.source.topic} / p{job.source.partition} / {job.source.fromOffset}–{job.source.toOffset}
          </span>
          <span aria-hidden className="mx-2 text-muted">
            →
          </span>
          <span className={`rounded-md px-2 py-0.5 font-mono text-[0.8rem] ring-1 ring-inset ${job.plan.production ? "bg-danger-soft text-danger ring-danger/40" : "bg-sandbox-soft text-sandbox ring-sandbox/30"}`}>
            {name(job.target)} / {job.target.topic}
          </span>
        </p>
        <p className="mt-1 text-xs text-muted">
          Requested by {job.requestedBy.displayName} at <span className="num">{fmtTime(job.createdAt)}</span>
          {job.approvedBy ? <>, approved by {job.approvedBy.displayName}</> : null}
          {job.status === "planned" ? (
            <>
              , expires <span className="num">{fmtTime(job.expiresAt)}</span> unless approved
            </>
          ) : null}
        </p>
      </div>

      {job.proposedByModel ? (
        <p role="note" className="rounded-xl border border-warn/40 bg-warn-soft px-4 py-3 text-sm">
          <strong className="text-warn">Proposed by the model (unverified).</strong> A person planned it from a diagnosis. Check the range, the target and the records yourself before approving.{" "}
          {job.proposalReportId ? (
            <Link to={`/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(job.source.clusterId)}/diagnostics/${encodeURIComponent(job.proposalReportId)}`} className="underline">
              See the diagnosis
            </Link>
          ) : null}
        </p>
      ) : null}

      {job.error ? (
        <p role="alert" className="rounded-lg border border-danger/40 bg-danger-soft px-4 py-3 text-sm text-danger">
          {job.error}
        </p>
      ) : null}

      {showProgress ? <Progress job={job} /> : null}

      <ReplayPlanView job={job} targetName={name(job.target)} />

      {canOperate && job.status === "planned" ? (
        job.plan.production ? (
          <ApproveProduction job={job} isAdmin={isAdmin} busy={approve.isPending} error={approve.error} onApprove={(t) => approve.mutate(t)} />
        ) : null
      ) : null}

      {canOperate ? (
        <div className="flex flex-wrap items-center gap-2">
          {job.status === "planned" && !job.plan.production ? (
            <ApproveSandbox busy={approve.isPending} error={approve.error} onApprove={() => approve.mutateAsync(undefined)} />
          ) : null}
          {job.status === "planned" ? (
            <Confirm
              label="Reject"
              ariaLabel="Reject this replay"
              title="Reject this replay?"
              description="Nothing is written. The job cannot be approved afterwards."
              confirmLabel="Reject"
              onConfirm={() => reject.mutateAsync()}
            />
          ) : null}
          {isActiveReplay(job.status) ? (
            <Confirm
              label="Cancel replay"
              ariaLabel="Cancel this replay"
              title="Cancel this replay?"
              description="A running job stops at its next record. Records already written stay written."
              confirmLabel="Cancel replay"
              onConfirm={() => cancel.mutateAsync()}
            />
          ) : null}
        </div>
      ) : null}

      <p className="rounded-lg border border-border bg-surface-2 px-4 py-3 text-sm text-muted">
        Delivery is at least once. Records after the last checkpoint may be written twice if the control plane restarts. Each replayed record carries the headers <code className="font-mono">streamcore-replay-id</code> and <code className="font-mono">streamcore-source</code> so consumers can recognise and de-duplicate replays.
      </p>
    </div>
  );
}
