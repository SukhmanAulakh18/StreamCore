import type { DiagnosticHypothesis, DiagnosticModelSection } from "@/api/types";
import { Reference, RunbookLink } from "@/components/diagnosticsBits";
import { Badge } from "@/components/ui/badge";
import { fmtInt, docsUrl } from "@/lib/utils";

function Hypothesis({ h, base }: { h: DiagnosticHypothesis; base: string }) {
  return (
    <li className="card space-y-2 p-4">
      <div className="flex flex-wrap items-baseline gap-x-3 gap-y-1">
        <h4 className="font-semibold break-words">{h.cause}</h4>
        {h.category ? <code className="font-mono text-xs text-muted">{h.category}</code> : null}
        <Badge>{h.confidence} confidence</Badge>
        {h.unsupported ? <Badge tone="warn">unsupported: no valid evidence</Badge> : null}
      </div>
      <p className="text-sm break-words">{h.explanation}</p>
      {h.evidence.length > 0 ? (
        <ul aria-label="Cited evidence" className="space-y-1">
          {h.evidence.map((e, i) => (
            <li key={i}>
              <span className="text-xs text-muted">{e.kind} </span>
              <Reference e={e} base={base} />
            </li>
          ))}
        </ul>
      ) : null}
      {h.droppedEvidence > 0 ? (
        <p className="text-xs text-muted">
          {fmtInt(h.droppedEvidence)} cited reference(s) not in the snapshot were dropped.
        </p>
      ) : null}
    </li>
  );
}

/** What the run used, also when it gave no answer: it was billed either way. */
function Usage({ model }: { model: DiagnosticModelSection }) {
  const parts = [
    model.effort ? `${model.model} (effort ${model.effort})` : model.model,
    `${fmtInt(model.turns ?? 0)} turns`,
    `${fmtInt(model.toolCalls ?? 0)} tool calls`,
    `${fmtInt(model.inputTokens ?? 0)} input tokens`,
    `${fmtInt(model.outputTokens ?? 0)} output tokens`,
    model.cacheReadInputTokens === null ? null : `${fmtInt(model.cacheReadInputTokens)} read from cache`,
    model.cacheCreationInputTokens === null ? null : `${fmtInt(model.cacheCreationInputTokens)} written to cache`,
    model.latencyMs === null ? null : `${(model.latencyMs / 1000).toFixed(1)} s`,
    model.estimatedCostUsd === null ? "cost unknown" : `~$${model.estimatedCostUsd.toFixed(4)}`,
  ];
  return (
    <p aria-label="Model usage" className="num text-xs text-muted">
      {parts.filter((p) => p !== null).join(" · ")}
    </p>
  );
}

/** The optional model's answer, shown after and apart from the rule findings. Its text is only ever plain text. */
export function ModelPanel({ model, base }: { model: DiagnosticModelSection; base: string }) {
  return (
    <section aria-labelledby="model-h" className="space-y-3">
      <h3 id="model-h" className="text-base font-semibold">
        Model
      </h3>
      {!model.used ? (
        <p className="text-sm text-muted">
          No model used: {model.reason}
          {model.reason === "no model configured" ? (
            <>
              .{" "}
              <a href={docsUrl("diagnostics/README.md#optional-model")} target="_blank" rel="noreferrer" className="text-accent underline">
                How to enable a model
              </a>
            </>
          ) : null}
        </p>
      ) : (
        <>
          <p className="flex flex-wrap items-center gap-2 text-sm text-muted">
            <Badge tone="warn">Model-generated, unverified</Badge>
            <span>
              {model.provider} / <code className="font-mono text-xs">{model.model}</code>
              {model.requestedModel ? ` (requested ${model.requestedModel})` : null}
            </span>
          </p>
          <p className="text-sm break-words">{model.summary}</p>
          {model.runbook ? (
            <p>
              <RunbookLink anchor={model.runbook} />
            </p>
          ) : null}
          {model.hypotheses.length === 0 ? (
            <p className="text-sm text-muted">The model gave no hypotheses.</p>
          ) : (
            <ol aria-label="Hypotheses" className="space-y-3">
              {model.hypotheses.map((h, i) => (
                <Hypothesis key={i} h={h} base={base} />
              ))}
            </ol>
          )}
        </>
      )}
      {model.turns ? <Usage model={model} /> : null}
    </section>
  );
}
