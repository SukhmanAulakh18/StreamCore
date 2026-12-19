import { useState } from "react";
import type { KafkaEvent, ReplayJob } from "@/api/types";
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
        <div role="alert" className="rounded-lg border border-danger/50 bg-danger-soft p-4">
          <p className="font-semibold text-danger">PRODUCTION replay</p>
          <p className="mt-1 text-sm">
            The target cluster <strong>{targetName}</strong> is not a sandbox. These records will be written to topic <code className="font-mono">{job.target.topic}</code>, and every consumer of that topic will see them. Approving needs a workspace admin and the exact target topic name typed in.
          </p>
        </div>
      ) : null}
      <dl className="grid grid-cols-2 gap-x-6 gap-y-3 rounded-lg border border-border bg-surface p-4 text-sm sm:grid-cols-4">
        <div>
          <dt className="text-xs text-muted">Records</dt>
          <dd className="num text-base font-semibold">{fmtInt(plan.records)}</dd>
        </div>
        <div>
          <dt className="text-xs text-muted">Size</dt>
          <dd className="num text-base font-semibold">{fmtBytes(plan.bytes)}</dd>
        </div>
        <div>
          <dt className="text-xs text-muted">First offset</dt>
          <dd className="num text-base font-semibold">{fmtInt(plan.firstOffset)}</dd>
        </div>
        <div>
          <dt className="text-xs text-muted">Last offset</dt>
          <dd className="num text-base font-semibold">{fmtInt(plan.lastOffset)}</dd>
        </div>
        <div className="col-span-2 sm:col-span-4">
          <dt className="text-xs text-muted">Target</dt>
          <dd>
            <EnvBadge production={plan.production} /> <span className="ml-1">{targetName}</span> / <span className="font-mono">{job.target.topic}</span>
          </dd>
        </div>
        <div className="col-span-2 sm:col-span-4">
          <dt className="text-xs text-muted">Options</dt>
          <dd className="num">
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
