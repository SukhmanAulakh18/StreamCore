import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useId, useState, type FormEvent } from "react";
import { useNavigate } from "react-router";
import { api } from "@/api/client";
import type { ReplayCreate } from "@/api/types";
import { CreateTopicDialog, useCanCreateTopic } from "@/components/CreateTopicDialog";
import { FormError, toApiError } from "@/components/form";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Select } from "@/components/ui/select";
import { clusterLabel, sandboxFirst, useAllClusters } from "@/lib/clusters";
import { useDebounced } from "@/lib/useDebounced";
import { newIdempotencyKey } from "@/lib/uuid";

export const TOPIC_RE = /^[A-Za-z0-9._-]{1,249}$/;
// Contract limits (ReplayOptions).
export const MAX_RPS = 10_000;
export const MAX_RECORDS = 1_000_000;

export interface ReplayPrefill {
  /** Source cluster (the one being browsed). */
  clusterId: string;
  topic: string;
  partition: number;
  from: number;
  to: number;
  filter?: string;
  /** Preselected target, for "Replay to original topic". */
  targetClusterId?: string;
  targetTopic?: string;
}

const isUint = (v: string) => /^\d+$/.test(v.trim());
const inRange = (v: string, min: number, max: number) => isUint(v) && Number(v) >= min && Number(v) <= max;

function Num({ label, value, onChange, hint, max }: { label: string; value: string; onChange: (v: string) => void; hint?: string; max?: number }) {
  const id = useId();
  return (
    <div>
      <label htmlFor={id} className="mb-1 block text-sm font-medium">
        {label}
      </label>
      <Input id={id} className="num" type="number" min={0} {...(max !== undefined ? { max } : {})} value={value} onChange={(e) => onChange(e.target.value)} />
      {hint ? <p className="mt-1 text-xs text-muted">{hint}</p> : null}
    </div>
  );
}

function ReplayForm({ ws, prefill, onClose }: { ws: string; prefill: ReplayPrefill; onClose: () => void }) {
  const navigate = useNavigate();
  const qc = useQueryClient();
  const clusters = useAllClusters(ws);
  // One key per opened form: a retry of the same submit reuses it, so the server never plans twice.
  const [idemKey] = useState(newIdempotencyKey);
  const [topic, setTopic] = useState(prefill.topic);
  const [partition, setPartition] = useState(String(prefill.partition));
  const [from, setFrom] = useState(String(prefill.from));
  const [to, setTo] = useState(String(prefill.to));
  const [filter, setFilter] = useState(prefill.filter ?? "");
  const [targetCluster, setTargetCluster] = useState<string | null>(prefill.targetClusterId ?? null);
  const [targetTopic, setTargetTopic] = useState(prefill.targetTopic ?? "");
  const [keepKeys, setKeepKeys] = useState(true);
  const [keepHeaders, setKeepHeaders] = useState(true);
  const [keepTimestamps, setKeepTimestamps] = useState(false);
  const [rps, setRps] = useState("500");
  const [maxRecords, setMaxRecords] = useState("100000");
  const [err, setErr] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);

  const items = sandboxFirst(clusters.data?.items ?? []);
  const targetId = targetCluster ?? items[0]?.id ?? "";
  const target = items.find((c) => c.id === targetId);
  const [creating, setCreating] = useState(false);
  const canCreate = useCanCreateTopic(target);
  const search = useDebounced(targetTopic.trim(), 200);
  // Suggestions only: any name can still be typed, and the server checks it.
  const existing = useQuery({
    queryKey: ["topics", ws, targetId, "picker", search],
    queryFn: ({ signal }) => api.listTopics(ws, targetId, { q: search, limit: 50 }, signal),
    enabled: !!targetId,
  });
  const names = existing.data?.items.map((t) => t.name) ?? [];
  const unknown = !!search && search === targetTopic && existing.isSuccess && !existing.data.nextCursor && !names.includes(search);

  const valid =
    TOPIC_RE.test(topic) &&
    TOPIC_RE.test(targetTopic) &&
    isUint(partition) &&
    isUint(from) &&
    isUint(to) &&
    Number(from) <= Number(to) &&
    inRange(rps, 1, MAX_RPS) &&
    inRange(maxRecords, 1, MAX_RECORDS) &&
    !!target;

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (!valid) return;
    setBusy(true);
    setErr(null);
    const body: ReplayCreate = {
      source: {
        clusterId: prefill.clusterId,
        topic,
        partition: Number(partition),
        fromOffset: Number(from),
        toOffset: Number(to),
        ...(filter.trim() ? { filter: filter.trim() } : {}),
      },
      target: { clusterId: targetId, topic: targetTopic },
      options: { keepKeys, keepHeaders, keepTimestamps, recordsPerSecond: Number(rps), maxRecords: Number(maxRecords) },
    };
    try {
      const job = await api.createReplay(ws, body, idemKey);
      await qc.invalidateQueries({ queryKey: ["replays"] });
      onClose();
      navigate(`/w/${encodeURIComponent(ws)}/replays/${encodeURIComponent(job.id)}`);
    } catch (e2) {
      setErr(toApiError(e2));
      setBusy(false);
    }
  };

  const lab = "mb-1 block text-sm font-medium";
  const topicId = useId();
  const tTopicId = useId();
  const listId = useId();
  const filterId = useId();
  const rangeBad = isUint(from) && isUint(to) && Number(from) > Number(to);
  return (
    <>
    <form onSubmit={(e) => void submit(e)} className="mt-4 space-y-4" noValidate autoComplete="off">
      <fieldset className="space-y-3 rounded-md border border-border p-3">
        <legend className="px-1 text-sm font-medium">Source (same cluster)</legend>
        <div>
          <label htmlFor={topicId} className={lab}>
            Source topic
          </label>
          <Input id={topicId} className="font-mono" value={topic} maxLength={249} onChange={(e) => setTopic(e.target.value)} aria-invalid={!TOPIC_RE.test(topic)} />
        </div>
        <div className="grid grid-cols-3 gap-3">
          <Num label="Partition" value={partition} onChange={setPartition} />
          <Num label="From offset" value={from} onChange={setFrom} />
          <Num label="To offset (inclusive)" value={to} onChange={setTo} />
        </div>
        {rangeBad ? (
          <p role="alert" className="text-sm text-danger">
            From offset must not be greater than To offset.
          </p>
        ) : null}
        <div>
          <label htmlFor={filterId} className={lab}>
            Filter (optional)
          </label>
          <Input id={filterId} value={filter} maxLength={200} onChange={(e) => setFilter(e.target.value)} />
          <p className="mt-1 text-xs text-muted">Same matching as the event browser: key or value contains.</p>
        </div>
      </fieldset>

      <fieldset className="space-y-3 rounded-md border border-border p-3">
        <legend className="px-1 text-sm font-medium">Target</legend>
        <div>
          <span className={lab}>Target cluster</span>
          <Select
            label="Target cluster"
            className="w-full"
            value={targetId}
            options={items.map((c) => ({ value: c.id, label: clusterLabel(c) }))}
            onValueChange={setTargetCluster}
          />
          {target && !target.isSandbox ? (
            <p className="mt-1 text-sm text-warn">This is a production cluster. The replay needs an admin to approve it and a typed confirmation.</p>
          ) : null}
        </div>
        <div>
          <label htmlFor={tTopicId} className={lab}>
            Target topic
          </label>
          <Input id={tTopicId} className="font-mono" list={listId} placeholder="Search or type a topic name" value={targetTopic} maxLength={249} onChange={(e) => setTargetTopic(e.target.value)} aria-invalid={targetTopic !== "" && !TOPIC_RE.test(targetTopic)} />
          <datalist id={listId}>
            {names.map((n) => (
              <option key={n} value={n} />
            ))}
          </datalist>
          {unknown ? <p className="mt-1 text-sm text-warn">The target cluster has no topic with this name.</p> : null}
          {canCreate ? (
            <Button type="button" size="sm" variant="ghost" className="mt-1" onClick={() => setCreating(true)}>
              Create topic…
            </Button>
          ) : null}
        </div>
      </fieldset>

      <fieldset className="space-y-3 rounded-md border border-border p-3">
        <legend className="px-1 text-sm font-medium">Options</legend>
        <div className="flex flex-wrap gap-x-5 gap-y-1 text-sm">
          <label className="flex items-center gap-2">
            <input type="checkbox" checked={keepKeys} onChange={(e) => setKeepKeys(e.target.checked)} /> Keep keys
          </label>
          <label className="flex items-center gap-2">
            <input type="checkbox" checked={keepHeaders} onChange={(e) => setKeepHeaders(e.target.checked)} /> Keep headers
          </label>
          <label className="flex items-center gap-2">
            <input type="checkbox" checked={keepTimestamps} onChange={(e) => setKeepTimestamps(e.target.checked)} /> Keep timestamps
          </label>
        </div>
        <div className="grid grid-cols-2 gap-3">
          <Num label="Records per second" value={rps} onChange={setRps} max={MAX_RPS} hint={`1 to ${MAX_RPS.toLocaleString("en-US")}`} />
          <Num label="Max records" value={maxRecords} onChange={setMaxRecords} max={MAX_RECORDS} hint={`1 to ${MAX_RECORDS.toLocaleString("en-US")}`} />
        </div>
      </fieldset>

      <p className="text-sm text-muted">Creating the plan is a dry run: it counts and samples the records and writes nothing to Kafka. Nothing runs until the plan is approved.</p>
      <FormError error={err} />
      <DialogFooter>
        <DialogClose asChild>
          <Button type="button">Cancel</Button>
        </DialogClose>
        <Button type="submit" variant="primary" disabled={busy || !valid}>
          {busy ? "Planning…" : "Create plan"}
        </Button>
      </DialogFooter>
    </form>
    {target ? (
      <CreateTopicDialog ws={ws} cluster={target} open={creating} initialName={targetTopic} onClose={() => setCreating(false)} onCreated={setTargetTopic} />
    ) : null}
    </>
  );
}

/** Controlled by `prefill`: null is closed. The form remounts on every open, which also draws a fresh Idempotency-Key. */
export function ReplayDialog({ ws, prefill, onClose }: { ws: string; prefill: ReplayPrefill | null; onClose: () => void }) {
  return (
    <Dialog open={prefill !== null} onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-h-[calc(100vh-2rem)] overflow-y-auto">
        <DialogTitle>Replay events</DialogTitle>
        <DialogDescription>Copy a range of records to a topic. You will review a plan before anything is written.</DialogDescription>
        {prefill ? <ReplayForm ws={ws} prefill={prefill} onClose={onClose} /> : null}
      </DialogContent>
    </Dialog>
  );
}
