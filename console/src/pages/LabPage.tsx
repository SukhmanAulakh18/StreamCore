import { useQuery } from "@tanstack/react-query";
import { useId, useState, type FormEvent } from "react";
import { Link, useNavigate } from "react-router";
import { api } from "@/api/client";
import type { Experiment, LabRunCreate, SampleBug, SampleBugId } from "@/api/types";
import { FormError, toApiError } from "@/components/form";
import { ErrorState, Loading, PageHeader } from "@/components/states";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Select } from "@/components/ui/select";
import { useAllClusters } from "@/lib/clusters";
import { useCan, useWs } from "@/lib/workspace";

type Draft = Record<string, string | boolean>;

const draftFrom = (defaults: Record<string, unknown>): Draft => {
  const d: Draft = {};
  for (const [k, v] of Object.entries(defaults)) {
    if (typeof v === "number") d[k] = String(v);
    else if (typeof v === "boolean") d[k] = v;
  }
  return d;
};

/** Only the values that differ from the defaults. */
export function configOverrides(defaults: Record<string, unknown>, draft: Draft): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(draft)) {
    const def = defaults[k];
    if (typeof def === "number" && typeof v === "string") {
      const n = Number(v);
      if (v.trim() !== "" && Number.isFinite(n) && n !== def) out[k] = n;
    } else if (typeof def === "boolean" && v !== def) out[k] = v;
  }
  return out;
}

function RunForm({ ws, exp, bugs, onClose }: { ws: string; exp: Experiment; bugs: SampleBug[]; onClose: () => void }) {
  const navigate = useNavigate();
  const clusters = useAllClusters(ws);
  const sandboxes = (clusters.data?.items ?? []).filter((c) => c.isSandbox).sort((a, b) => a.name.localeCompare(b.name));
  const [clusterId, setClusterId] = useState<string | null>(null);
  const [draft, setDraft] = useState<Draft>(() => draftFrom(exp.defaults));
  const [picked, setPicked] = useState<Set<string>>(() => new Set(exp.catches));
  const [err, setErr] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const baseId = useId();
  const chosen = clusterId ?? sandboxes[0]?.id ?? "";
  const keys = Object.keys(draft);

  const overLimit = (k: string) => {
    const lim = exp.limits[k];
    return typeof lim === "number" && Number(draft[k]) > lim;
  };
  const valid = !!chosen && !keys.some((k) => typeof draft[k] === "string" && (draft[k] === "" || !Number.isFinite(Number(draft[k])) || overLimit(k)));

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (!valid) return;
    setBusy(true);
    setErr(null);
    const config = configOverrides(exp.defaults, draft);
    const body: LabRunCreate = {
      experiment: exp.id,
      clusterId: chosen,
      ...(Object.keys(config).length ? { config } : {}),
      sampleBugs: bugs.map((b) => b.id).filter((id) => picked.has(id)) as SampleBugId[],
    };
    try {
      const run = await api.startLabRun(ws, body);
      onClose();
      navigate(`/w/${encodeURIComponent(ws)}/lab/runs/${encodeURIComponent(run.id)}`);
    } catch (e2) {
      setErr(toApiError(e2));
      setBusy(false);
    }
  };

  if (clusters.isPending) return <Loading label="Loading clusters" />;
  if (sandboxes.length === 0) {
    return (
      <div className="mt-4 text-sm">
        <p role="status" className="rounded-md border border-warn/40 bg-warn-soft px-3 py-2 text-warn">
          This workspace has no sandbox cluster.
        </p>
        <p className="mt-2 text-muted">Lab experiments inject faults, so they only run against sandbox clusters. A workspace admin can mark a cluster as a sandbox from Clusters, Edit, then Sandbox cluster. Only mark clusters whose consumers have no real side effects.</p>
        <DialogFooter>
          <DialogClose asChild>
            <Button>Close</Button>
          </DialogClose>
        </DialogFooter>
      </div>
    );
  }
  return (
    <form onSubmit={(e) => void submit(e)} className="mt-4 space-y-4" noValidate>
      <div>
        <span className="mb-1 block text-sm font-medium">Sandbox cluster</span>
        <Select label="Sandbox cluster" className="w-full" value={chosen} options={sandboxes.map((c) => ({ value: c.id, label: c.name }))} onValueChange={setClusterId} />
      </div>
      {keys.length > 0 ? (
        <fieldset className="space-y-3 rounded-md border border-border p-3">
          <legend className="px-1 text-sm font-medium">Configuration</legend>
          <div className="grid grid-cols-2 gap-3">
            {keys.map((k) => {
              const v = draft[k];
              const lim = exp.limits[k];
              const id = `${baseId}-${k}`;
              return typeof v === "boolean" ? (
                <label key={k} className="flex items-center gap-2 text-sm">
                  <input type="checkbox" checked={v} onChange={(e) => setDraft({ ...draft, [k]: e.target.checked })} /> {k}
                </label>
              ) : (
                <div key={k}>
                  <label htmlFor={id} className="mb-1 block text-sm font-medium">
                    {k}
                  </label>
                  <Input
                    id={id}
                    className="num"
                    type="number"
                    min={0}
                    {...(typeof lim === "number" ? { max: lim } : {})}
                    value={String(v)}
                    aria-invalid={overLimit(k)}
                    onChange={(e) => setDraft({ ...draft, [k]: e.target.value })}
                  />
                  <p className="mt-1 text-xs text-muted">
                    default <span className="num">{String(exp.defaults[k])}</span>
                    {typeof lim === "number" ? (
                      <>
                        , max <span className="num">{lim}</span>
                      </>
                    ) : null}
                  </p>
                </div>
              );
            })}
          </div>
        </fieldset>
      ) : null}
      <fieldset className="space-y-2 rounded-md border border-border p-3">
        <legend className="px-1 text-sm font-medium">Seeded bugs in the sample consumer</legend>
        <p className="text-xs text-muted">The bugs this experiment catches are on. Turn bugs off to see a passing run.</p>
        {bugs.map((b) => (
          <label key={b.id} className="flex items-start gap-2 text-sm">
            <input
              type="checkbox"
              className="mt-1"
              checked={picked.has(b.id)}
              onChange={(e) => {
                const next = new Set(picked);
                if (e.target.checked) next.add(b.id);
                else next.delete(b.id);
                setPicked(next);
              }}
            />
            <span>
              <span className="font-mono">{b.id}</span>
              <span className="block text-xs text-muted">{b.description}</span>
            </span>
          </label>
        ))}
      </fieldset>
      <FormError error={err} />
      <DialogFooter>
        <DialogClose asChild>
          <Button type="button">Cancel</Button>
        </DialogClose>
        <Button type="submit" variant="primary" disabled={busy || !valid}>
          {busy ? "Starting…" : "Start run"}
        </Button>
      </DialogFooter>
    </form>
  );
}

function RunDialog({ ws, exp, bugs }: { ws: string; exp: Experiment; bugs: SampleBug[] }) {
  const [open, setOpen] = useState(false);
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <Button variant="primary" size="sm" aria-label={`Run ${exp.name}`}>
          Run…
        </Button>
      </DialogTrigger>
      <DialogContent className="max-h-[calc(100vh-2rem)] overflow-y-auto">
        <DialogTitle>Run {exp.name}</DialogTitle>
        <DialogDescription>Runs against a sandbox cluster only. One run at a time per workspace.</DialogDescription>
        {open ? <RunForm ws={ws} exp={exp} bugs={bugs} onClose={() => setOpen(false)} /> : null}
      </DialogContent>
    </Dialog>
  );
}

export function LabPage() {
  const ws = useWs();
  const canRun = useCan("operator");
  const q = useQuery({ queryKey: ["lab-experiments", ws], queryFn: ({ signal }) => api.listExperiments(ws, signal), staleTime: 60_000 });
  return (
    <div>
      <PageHeader title="Reliability lab" sub="Inject a fault into a sample consumer on a sandbox cluster and check which invariants still hold. Seeded bugs show what a failing run looks like.">
        <Button asChild>
          <Link to={`/w/${encodeURIComponent(ws)}/lab/runs`}>Runs</Link>
        </Button>
      </PageHeader>
      {q.isPending ? (
        <Loading label="Loading experiments" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : (
        <ul className="grid gap-4 md:grid-cols-2" aria-label="Experiments">
          {q.data.items.map((x) => (
            <li key={x.id} className="card flex flex-col p-4">
              <div className="flex items-start justify-between gap-3">
                <h2 className="text-base font-semibold">{x.name}</h2>
                {!canRun ? null : q.data.unavailable[x.id] ? (
                  <Button variant="primary" size="sm" disabled aria-label={`Run ${x.name}`} aria-describedby={`${x.id}-unavailable`}>
                    Run…
                  </Button>
                ) : (
                  <RunDialog ws={ws} exp={x} bugs={q.data.sampleBugs} />
                )}
              </div>
              <p className="mt-1 text-sm text-muted">{x.description}</p>
              {q.data.unavailable[x.id] ? (
                <p id={`${x.id}-unavailable`} className="mt-2 rounded-md border border-warn/40 bg-warn-soft px-3 py-2 text-sm break-words text-warn">
                  {q.data.unavailable[x.id]}
                </p>
              ) : null}
              <div className="mt-3">
                <p className="text-xs font-medium text-muted">Checks</p>
                <div className="mt-1 flex flex-wrap gap-1.5">
                  {x.invariants.map((i) => (
                    <Badge key={i} className="font-mono">
                      {i}
                    </Badge>
                  ))}
                </div>
              </div>
              <div className="mt-3">
                <p className="text-xs font-medium text-muted">Catches seeded bugs</p>
                <div className="mt-1 flex flex-wrap gap-1.5">
                  {x.catches.length === 0 ? <span className="text-xs text-muted">none</span> : x.catches.map((b) => (
                    <Badge key={b} tone="warn" className="font-mono">
                      {b}
                    </Badge>
                  ))}
                </div>
              </div>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
