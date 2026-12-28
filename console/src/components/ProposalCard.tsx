import { useMutation, useQueryClient } from "@tanstack/react-query";
import { Link, useNavigate } from "react-router";
import { api } from "@/api/client";
import type { DiagnosticProposal } from "@/api/types";
import { FormError } from "@/components/form";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { fmtInt } from "@/lib/utils";
import { useCan, useWs } from "@/lib/workspace";

/**
 * A replay the model proposed (ADR-0028). Planning it opens the ordinary replay page, where it is reviewed and approved.
 * The server decides who may do either.
 */
export function ProposalCard({ proposal: p, reportId }: { proposal: DiagnosticProposal; reportId: string }) {
  const ws = useWs();
  const canOperate = useCan("operator");
  const navigate = useNavigate();
  const qc = useQueryClient();
  const replays = `/w/${encodeURIComponent(ws)}/replays`;
  const refresh = () => qc.invalidateQueries({ queryKey: ["diagnostic-report", ws] });
  const plan = useMutation({
    mutationFn: () => api.planProposal(ws, reportId),
    onSuccess: (job) => {
      void refresh();
      void navigate(`${replays}/${encodeURIComponent(job.id)}`);
    },
    onError: () => void refresh(),
  });
  const dismiss = useMutation({ mutationFn: () => api.dismissProposal(ws, reportId), onSettled: () => void refresh() });
  const busy = plan.isPending || dismiss.isPending;

  return (
    <section aria-label="Proposed action" className="card space-y-3 p-4 text-sm">
      <div className="flex flex-wrap items-center gap-2">
        <h3 className="text-base font-semibold">Proposed action: {p.kind}</h3>
        <Badge tone="warn">Proposed by the model (unverified)</Badge>
      </div>
      <p>
        From <code className="font-mono break-all">{p.sourceTopic}</code> (partition {p.sourcePartition}, offsets {fmtInt(p.fromOffset)} to {fmtInt(p.toOffset)}) into{" "}
        <code className="font-mono break-all">{p.targetTopic}</code>
      </p>
      <p className="break-words">{p.reason}</p>
      {p.status === "open" ? (
        canOperate ? (
          <>
            <p className="text-muted">Planning is a dry run that writes nothing. The replay still has to be approved.</p>
            <div className="flex flex-wrap gap-2">
              <Button variant="primary" disabled={busy} onClick={() => plan.mutate()}>
                {plan.isPending ? "Planning…" : "Plan this replay"}
              </Button>
              <Button disabled={busy} onClick={() => dismiss.mutate()}>
                Dismiss
              </Button>
            </div>
          </>
        ) : (
          <p className="text-muted">An operator can plan or dismiss it.</p>
        )
      ) : p.status === "planned" && p.replayId ? (
        <Link to={`${replays}/${encodeURIComponent(p.replayId)}`} className="underline">
          Open the planned replay
        </Link>
      ) : (
        <p className="text-muted">Dismissed.</p>
      )}
      <FormError error={plan.error ?? dismiss.error} />
    </section>
  );
}
