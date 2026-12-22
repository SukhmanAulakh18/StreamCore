import { useQuery } from "@tanstack/react-query";
import { Link, useParams } from "react-router";
import { api } from "@/api/client";
import type { DiagnosticEvidence, DiagnosticFinding, DiagnosticReport } from "@/api/types";
import { Stat, StatStrip } from "@/components/Bars";
import { DIAGNOSTIC_POLL_MS, DiagnosticStatusBadge, SEVERITIES } from "@/components/diagnosticsBits";
import { IconBack } from "@/components/icons";
import { EmptyState, ErrorState, Loading } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtInt, fmtTime } from "@/lib/utils";
import { useWs } from "@/lib/workspace";

const linkClass = "font-medium text-accent underline-offset-4 hover:underline";

/** What an evidence row points at. Names are untrusted: they are only ever text and encoded path segments. */
function Reference({ e, base }: { e: DiagnosticEvidence; base: string }) {
  return (
    <span className="font-mono text-xs break-all">
      {e.group !== null ? (
        <Link to={`${base}/groups/${encodeURIComponent(e.group)}`} className={linkClass}>
          {e.group}
        </Link>
      ) : null}
      {e.group !== null && e.topic !== null ? " · " : null}
      {e.topic !== null ? (
        <Link to={`${base}/topics/${encodeURIComponent(e.topic)}`} className={linkClass}>
          {e.topic}
        </Link>
      ) : null}
      {e.partition !== null ? <span className="text-muted"> partition {e.partition}</span> : null}
    </span>
  );
}

function Finding({ f, base }: { f: DiagnosticFinding; base: string }) {
  return (
    <article className="card space-y-3 p-4">
      <div className="flex flex-wrap items-baseline gap-x-3 gap-y-1">
        <h4 className="font-semibold">{f.title}</h4>
        <code className="font-mono text-xs text-muted">{f.ruleId}</code>
      </div>
      <p className="text-sm">{f.explanation}</p>
      <Table aria-label={`Evidence for ${f.title}`}>
        <THead>
          <TR>
            <TH>Kind</TH>
            <TH>Reference</TH>
            <TH>Metric</TH>
            <TH>Value</TH>
            <TH>Threshold</TH>
          </TR>
        </THead>
        <TBody>
          {f.evidence.map((e, i) => (
            <TR key={i}>
              <TD className="whitespace-nowrap text-muted">{e.kind}</TD>
              <TD>
                <Reference e={e} base={base} />
              </TD>
              <TD className="font-mono text-xs">{e.metric}</TD>
              <TD className="num">{e.value}</TD>
              <TD className="num text-muted">{e.threshold ?? "–"}</TD>
            </TR>
          ))}
        </TBody>
      </Table>
      {f.nextChecks.length > 0 ? (
        <div>
          <h5 className="text-xs font-medium text-muted">Next checks</h5>
          <ul className="mt-1 list-disc pl-5 text-sm">
            {f.nextChecks.map((c, i) => (
              <li key={i}>{c}</li>
            ))}
          </ul>
        </div>
      ) : null}
    </article>
  );
}

function Results({ report, base }: { report: DiagnosticReport; base: string }) {
  const s = report.snapshot;
  return (
    <>
      {s ? (
        <StatStrip>
          <Stat label="Sample window">{Math.round(s.windowMillis / 100) / 10} s</Stat>
          <Stat label="Sampled at">
            <span className="text-sm">{fmtTime(s.secondAt)}</span>
          </Stat>
          <Stat label="Topics">{fmtInt(s.topics.length)}</Stat>
          <Stat label="Consumer groups">{fmtInt(s.groups.length)}</Stat>
        </StatStrip>
      ) : null}
      {s && (s.limits.topicsCapped || s.limits.groupsCapped) ? (
        <p role="note" className="rounded-xl border border-warn/40 bg-warn-soft px-4 py-3 text-sm">
          <strong className="text-warn">The snapshot was capped.</strong>{" "}
          {s.limits.topicsCapped ? `Only the first ${fmtInt(s.limits.maxTopics)} topics by name were read. ` : null}
          {s.limits.groupsCapped ? `Only the first ${fmtInt(s.limits.maxGroups)} consumer groups by name were read. ` : null}
          This report says nothing about what was left out.
        </p>
      ) : null}
      <section aria-labelledby="findings-h" className="space-y-4">
        <h3 id="findings-h" className="text-base font-semibold">
          Findings <span className="num font-normal text-muted">({report.findings.length})</span>
        </h3>
        {report.findings.length === 0 ? (
          <EmptyState title="No rule matched">
            None of the rule conditions held in this window. It does not mean the cluster or the application is healthy: causes such as application bugs, broker disks or client configuration are outside the rules, and slow trends may not show in a few seconds.
          </EmptyState>
        ) : (
          SEVERITIES.map((sev) => {
            const group = report.findings.filter((f) => f.severity === sev.id);
            if (group.length === 0) return null;
            return (
              <section key={sev.id} aria-label={`${sev.label} findings`} className="space-y-3">
                <Badge tone={sev.tone} dot>
                  {sev.label} <span className="num">({group.length})</span>
                </Badge>
                {group.map((f, i) => (
                  <Finding key={`${f.ruleId}-${i}`} f={f} base={base} />
                ))}
              </section>
            );
          })
        )}
      </section>
    </>
  );
}

export function DiagnosticReportPage() {
  const { clusterId = "", reportId = "" } = useParams();
  const ws = useWs();
  const q = useQuery({
    queryKey: ["diagnostic-report", ws, clusterId, reportId],
    queryFn: ({ signal }) => api.getDiagnosticReport(ws, clusterId, reportId, signal),
    refetchInterval: (query) => (query.state.data?.status === "RUNNING" ? DIAGNOSTIC_POLL_MS : false),
  });
  if (q.isPending) return <Loading label="Loading report" />;
  if (q.isError && !q.data) return <ErrorState error={q.error} onRetry={() => void q.refetch()} />;
  const report = q.data;
  const base = `/w/${encodeURIComponent(ws)}/clusters/${encodeURIComponent(clusterId)}`;
  return (
    <div className="space-y-5">
      <div>
        <Link to={`${base}/diagnostics`} className="inline-flex items-center gap-1.5 text-sm text-muted hover:text-fg">
          <IconBack className="size-3.5" />
          All reports
        </Link>
        <div className="mt-2 flex flex-wrap items-center gap-3">
          <h2 className="text-lg font-semibold tracking-tight">Diagnosis report</h2>
          <DiagnosticStatusBadge status={report.status} />
        </div>
        <p className="mt-1 text-sm text-muted">
          Started by {report.startedBy} at <span className="num">{fmtTime(report.startedAt)}</span>
        </p>
      </div>
      {report.status === "RUNNING" ? (
        <p role="status" className="text-sm text-muted">
          Collecting two samples. This page refreshes until the report is ready.
        </p>
      ) : null}
      {report.status === "FAILED" ? (
        <p role="alert" className="text-sm text-danger">
          {report.error ?? "The diagnosis failed."}
        </p>
      ) : null}
      {report.status === "DONE" ? <Results report={report} base={base} /> : null}
      <section aria-labelledby="model-h">
        <h3 id="model-h" className="text-base font-semibold">
          Model
        </h3>
        <p className="mt-1 text-sm text-muted">{report.model.used ? "A model was used for this report." : `No model used: ${report.model.reason}`}</p>
      </section>
    </div>
  );
}
