import { useState } from "react";
import type { KafkaEvent, ReplayJob } from "@/api/types";
import { IconShield } from "@/components/icons";
import { EventDetails, EventRow } from "@/components/EventBrowser";
import { EnvBadge } from "@/components/replayBits";
import { Table, TBody, TH, THead, TR } from "@/components/ui/table";
import { fmtBytes, fmtInt } from "@/lib/utils";

// SECURITY (T-6): sample events come from user topics. They go through EventRow/EventDetails,
// which render text only.

export function ReplayPlanView({ job, targetName }: { job: ReplayJob; targetName: string }) {
  const [open, setOpen] = useState<KafkaEvent | null>(null);
  const { plan } = job;
  const hasError = plan.samples.some((e) => e.dlq);
  return (
    <section aria-label="Plan" className="space-y-4">
      {plan.production ? (
        <div role="alert" className="overflow-hidden rounded-xl border-2 border-danger bg-danger-soft shadow-md">
          <p className="flex items-center gap-2 bg-danger-solid px-4 py-2 text-sm font-bold tracking-wide text-danger-solid-fg">
            <IconShield className="size-4" />
            PRODUCTION replay
          </p>
          <p className="p-4 text-sm">
            The target cluster <strong>{targetName}</strong> is not a sandbox. These records will be written to topic <code className="font-mono font-semibold">{job.target.topic}</code>, and every consumer of that topic will see them. Approving needs a workspace admin and the exact target topic name typed in.
          </p>
        </div>
      ) : null}
      <dl className={`card grid grid-cols-2 gap-x-6 gap-y-4 p-5 text-sm sm:grid-cols-4 ${plan.production ? "border-danger/40" : ""}`}>
        <div>
          <dt className="text-xs font-medium text-muted">Records</dt>
          <dd className="num mt-0.5 text-xl font-semibold tracking-tight">{fmtInt(plan.records)}</dd>
        </div>
        <div>
          <dt className="text-xs font-medium text-muted">Size</dt>
          <dd className="num mt-0.5 text-xl font-semibold tracking-tight">{fmtBytes(plan.bytes)}</dd>
        </div>
        <div>
          <dt className="text-xs font-medium text-muted">First offset</dt>
          <dd className="num mt-0.5 text-xl font-semibold tracking-tight">{fmtInt(plan.firstOffset)}</dd>
        </div>
        <div>
          <dt className="text-xs font-medium text-muted">Last offset</dt>
          <dd className="num mt-0.5 text-xl font-semibold tracking-tight">{fmtInt(plan.lastOffset)}</dd>
        </div>
        <div className="col-span-2 border-t border-border pt-4 sm:col-span-4">
          <dt className="text-xs font-medium text-muted">Target</dt>
          <dd className="mt-1 flex flex-wrap items-center gap-2">
            <EnvBadge production={plan.production} /> <span>{targetName}</span> <span aria-hidden className="text-subtle">/</span> <span className="rounded-md bg-surface-2 px-1.5 py-0.5 font-mono text-[0.8rem] ring-1 ring-border ring-inset">{job.target.topic}</span>
          </dd>
        </div>
        <div className="col-span-2 sm:col-span-4">
          <dt className="text-xs font-medium text-muted">Options</dt>
          <dd className="num mt-1 text-muted">
            keys {job.options.keepKeys === false ? "dropped" : "kept"} · headers {job.options.keepHeaders === false ? "dropped" : "kept"} · timestamps {job.options.keepTimestamps ? "kept" : "new"} · {fmtInt(job.options.recordsPerSecond ?? 500)} records/s · max {fmtInt(job.options.maxRecords ?? 100000)} records
          </dd>
        </div>
      </dl>
      <div>
        <h3 className="mb-2 text-sm font-semibold">
          Sample records <span className="num font-normal text-muted">({plan.samples.length}, redacted)</span>
        </h3>
        {plan.samples.length === 0 ? (
          <p className="text-sm text-muted">No samples.</p>
        ) : (
          <Table>
            <THead>
              <TR>
                <TH>Offset</TH>
                <TH>Timestamp</TH>
                <TH>Key</TH>
                <TH>Value</TH>
                <TH className="text-right">Headers</TH>
                {hasError ? <TH>Error</TH> : null}
              </TR>
            </THead>
            <TBody>
              {plan.samples.map((e) => (
                <EventRow key={`${e.partition}-${e.offset}`} e={e} onOpen={setOpen} showError={hasError} />
              ))}
            </TBody>
          </Table>
        )}
      </div>
      <EventDetails event={open} onClose={() => setOpen(null)} />
    </section>
  );
}
