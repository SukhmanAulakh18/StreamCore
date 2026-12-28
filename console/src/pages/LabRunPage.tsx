import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, useParams } from "react-router";
import { api } from "@/api/client";
import type { LabRun } from "@/api/types";
import { Confirm } from "@/components/Confirm";
import { fmtValue, isScalar, LabStatusBadge, labVerdict } from "@/components/labBits";
import { IconCheck, IconX } from "@/components/icons";
import { ErrorState, Loading } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { useAllClusters } from "@/lib/clusters";
import { cn, fmtTime } from "@/lib/utils";
import { useCan, useWs } from "@/lib/workspace";

// SECURITY (T-6): evidence and measurements are server-built, but may contain keys and values from
// topics. Everything below is React text children, never HTML.

function Cell({ v }: { v: unknown }) {
  return isScalar(v) ? <span className="num break-all">{fmtValue(v)}</span> : <pre className="font-mono text-xs break-all whitespace-pre-wrap">{fmtValue(v)}</pre>;
}

function KvTable({ title, data }: { title: string; data: Record<string, unknown> }) {
  const rows = Object.entries(data);
  return (
    <section aria-label={title}>
      <h3 className="mb-2 text-sm font-semibold">{title}</h3>
      {rows.length === 0 ? (
        <p className="text-sm text-muted">Nothing recorded.</p>
      ) : (
        <Table>
          <TBody>
            {rows.map(([k, v]) => (
              <TR key={k}>
                <TD className="w-1/3 font-mono text-xs">{k}</TD>
                <TD>
                  <Cell v={v} />
                </TD>
              </TR>
            ))}
          </TBody>
        </Table>
      )}
    </section>
  );
}

function Compare({ baseline, fault }: { baseline: Record<string, unknown>; fault: Record<string, unknown> }) {
  const keys = [...new Set([...Object.keys(baseline), ...Object.keys(fault)])];
  return (
    <section aria-label="Baseline and fault measurements">
      <h3 className="mb-2 text-sm font-semibold">Measurements</h3>
      {keys.length === 0 ? (
        <p className="text-sm text-muted">Nothing recorded.</p>
      ) : (
        <Table>
          <THead>
            <TR>
              <TH>Measurement</TH>
              <TH>Baseline (no fault)</TH>
              <TH>With fault</TH>
            </TR>
          </THead>
          <TBody>
            {keys.map((k) => (
              <TR key={k}>
                <TD className="font-mono text-xs">{k}</TD>
                <TD>{k in baseline ? <Cell v={baseline[k]} /> : <span className="text-muted">–</span>}</TD>
                <TD>{k in fault ? <Cell v={fault[k]} /> : <span className="text-muted">–</span>}</TD>
              </TR>
            ))}
          </TBody>
        </Table>
      )}
    </section>
  );
}

function Report({ run }: { run: LabRun }) {
  const r = run.report;
  if (!r) return null;
  const passed = r.invariants.filter((i) => i.passed).length;
  return (
    <div className="space-y-6">
      {r.limitHit ? (
        <p role="status" className="rounded-lg border border-warn/40 bg-warn-soft px-4 py-3 text-sm text-warn">
          The run stopped early because a limit was hit: <span className="font-mono">{r.limitHit}</span>. Results may be incomplete.
        </p>
      ) : null}
      {r.invariants.length > 0 ? (
        <div className={`card flex flex-wrap items-center gap-4 p-5 ${passed === r.invariants.length ? "border-ok/40" : "border-danger/40"}`}>
          <span className={`grid size-11 shrink-0 place-items-center rounded-full ${passed === r.invariants.length ? "bg-ok-soft text-ok" : "bg-danger-soft text-danger"}`}>
            {passed === r.invariants.length ? <IconCheck className="size-6" /> : <IconX className="size-6" />}
          </span>
          <div className="min-w-0 flex-1">
            <p className="text-lg font-semibold tracking-tight">
              {passed === r.invariants.length ? "All invariants held under fault" : `${r.invariants.length - passed} ${r.invariants.length - passed === 1 ? "invariant" : "invariants"} violated`}
            </p>
            <p className="mt-0.5 text-sm text-muted">Each invariant below is checked against evidence the run collected.</p>
          </div>
          <div className="flex gap-1" aria-hidden>
            {r.invariants.map((i) => (
              <span key={i.invariant} title={i.invariant} className={`h-7 w-3 rounded-sm ${i.passed ? "bg-ok" : "bg-danger"}`} />
            ))}
          </div>
        </div>
      ) : null}
      <section aria-label="Invariants">
        <h2 className="mb-2 text-lg font-semibold tracking-tight">
          Invariants{" "}
          <span className="num text-sm font-normal text-muted">
            ({passed} of {r.invariants.length} passed)
          </span>
        </h2>
        <Table>
          <THead>
            <TR>
              <TH>Invariant</TH>
              <TH>Result</TH>
              <TH>Evidence</TH>
            </TR>
          </THead>
          <TBody>
            {r.invariants.map((i) => (
              <TR key={i.invariant} className={`align-top ${i.passed ? "" : "bg-danger-soft/40"}`}>
                <TD className="font-mono text-xs whitespace-nowrap">{i.invariant}</TD>
                <TD>
                  <Badge tone={i.passed ? "ok" : "danger"} dot>
                    {i.passed ? "pass" : "fail"}
                  </Badge>
                </TD>
                <TD>
                  <pre className="max-h-64 overflow-auto rounded-md bg-surface-2 p-2.5 font-mono text-xs break-all whitespace-pre-wrap ring-1 ring-border ring-inset">{JSON.stringify(i.evidence, null, 2)}</pre>
                </TD>
              </TR>
            ))}
          </TBody>
        </Table>
      </section>
      <Compare baseline={r.baseline} fault={r.fault} />
      <div className="grid gap-6 md:grid-cols-2">
        <KvTable title="Configuration" data={r.config} />
        <KvTable title="Environment" data={r.environment} />
      </div>
      <p className="text-sm">
        Cleanup of the topics and groups the run created:{" "}
        <Badge tone={r.cleanup === "done" ? "ok" : r.cleanup === "partial" ? "warn" : "danger"}>{r.cleanup}</Badge>
        {r.cleanup !== "done" ? <span className="ml-2 text-muted">Some lab topics or consumer groups may remain on the cluster; remove them by hand.</span> : null}
      </p>
    </div>
  );
}

export function LabRunPage() {
  const { runId = "" } = useParams();
  const ws = useWs();
  const qc = useQueryClient();
  const canOperate = useCan("operator");
  const clusters = useAllClusters(ws);
  const q = useQuery({
    queryKey: ["lab-run", ws, runId],
    queryFn: ({ signal }) => api.getLabRun(ws, runId, signal),
    refetchInterval: (query) => (query.state.data?.status === "running" ? 2000 : false),
  });
  const cancel = useMutation({
    mutationFn: () => api.cancelLabRun(ws, runId),
    onSuccess: (run) => {
      qc.setQueryData(["lab-run", ws, runId], run);
      void qc.invalidateQueries({ queryKey: ["lab-runs"] });
    },
  });
  if (q.isPending) return <Loading label="Loading run" />;
  if (q.isError) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const run = q.data;
  const cluster = clusters.data?.items.find((c) => c.id === run.clusterId)?.name ?? run.clusterId;
  const verdict = labVerdict(run.status, run.sampleBugs.length);
  return (
    <div className="space-y-5">
      <div>
        <nav aria-label="Breadcrumb" className="mb-1 text-sm text-muted">
          <Link to={`/w/${encodeURIComponent(ws)}/lab/runs`} className="hover:text-fg">
            Lab runs
          </Link>
          <span aria-hidden> / </span>
          <span aria-current="page" className="num">
            {run.id.slice(0, 8)}
          </span>
        </nav>
        <div className="flex flex-wrap items-center gap-3">
          <h1 className="font-mono text-[1.55rem] leading-tight font-semibold tracking-tight">{run.experiment}</h1>
          <LabStatusBadge status={run.status} />
          {run.status === "running" && canOperate ? (
            <Confirm
              label="Cancel run"
              ariaLabel="Cancel this run"
              title="Cancel this run?"
              description="The experiment stops and its topics and groups are cleaned up."
              confirmLabel="Cancel run"
              onConfirm={() => cancel.mutateAsync()}
            />
          ) : null}
        </div>
        <p className="mt-1 text-sm text-muted">
          On <span className="text-fg">{cluster}</span>, started by {run.startedBy.displayName} at <span className="num">{fmtTime(run.startedAt)}</span>
          {run.finishedAt ? (
            <>
              , finished <span className="num">{fmtTime(run.finishedAt)}</span>
            </>
          ) : null}
        </p>
        <p className="mt-1 text-sm">
          Seeded bugs:{" "}
          {run.sampleBugs.length === 0 ? (
            <span className="text-muted">none</span>
          ) : (
            run.sampleBugs.map((b) => (
              <Badge key={b} tone="warn" className="mr-1 font-mono">
                {b}
              </Badge>
            ))
          )}
        </p>
      </div>
      {verdict ? <p className={cn("mb-4 text-base font-semibold", verdict.tone === "ok" ? "text-ok" : "text-danger")}>{verdict.text}</p> : null}
      {run.status === "running" ? (
        <p role="status" className="text-sm text-muted">
          Running. This page refreshes every 2 seconds and shows the report when the run finishes.
        </p>
      ) : null}
      {run.status === "error" && !run.report ? <p role="alert" className="text-sm text-danger">The run ended with an error before it produced a report.</p> : null}
      <Report run={run} />
    </div>
  );
}
