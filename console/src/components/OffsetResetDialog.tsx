import { useQueryClient } from "@tanstack/react-query";
import { useId, useState, type FormEvent } from "react";
import { useNavigate } from "react-router";
import { api } from "@/api/client";
import type { ConsumerGroupDetail, OffsetReset, OffsetResetTarget } from "@/api/types";
import { FormError, toApiError } from "@/components/form";
import { OffsetResetPlanTable } from "@/components/offsetResetBits";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Select } from "@/components/ui/select";
import { useAllClusters } from "@/lib/clusters";
import { newIdempotencyKey } from "@/lib/uuid";

type Kind = OffsetResetTarget["kind"];

const KINDS: { value: Kind; label: string }[] = [
  { value: "earliest", label: "Earliest" },
  { value: "latest", label: "Latest" },
  { value: "timestamp", label: "A time" },
  { value: "offset", label: "Given offsets" },
  { value: "shift", label: "Shift by N" },
];

const isUint = (v: string) => /^\d+$/.test(v.trim());

function ResetForm({ ws, clusterId, group, onClose }: { ws: string; clusterId: string; group: ConsumerGroupDetail; onClose: () => void }) {
  const navigate = useNavigate();
  const qc = useQueryClient();
  const clusters = useAllClusters(ws);
  const cluster = clusters.data?.items.find((c) => c.id === clusterId);
  const topics = [...new Set(group.partitions.map((p) => p.topic))].sort();
  const [topic, setTopic] = useState(topics[0] ?? "");
  const partitions = group.partitions.filter((p) => p.topic === topic).map((p) => p.partition).sort((a, b) => a - b);
  const [excluded, setExcluded] = useState<number[]>([]);
  const chosen = partitions.filter((p) => !excluded.includes(p));
  const [kind, setKind] = useState<Kind>("latest");
  const [time, setTime] = useState("");
  const [shift, setShift] = useState("");
  const [offsets, setOffsets] = useState<Record<number, string>>({});
  const [reason, setReason] = useState("");
  const [planned, setPlanned] = useState<OffsetReset | null>(null);
  const [err, setErr] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const ids = { time: useId(), shift: useId(), reason: useId() };

  const at = time ? new Date(time) : null;
  const valid =
    topic !== "" &&
    chosen.length > 0 &&
    reason.trim() !== "" &&
    (kind !== "timestamp" || (at !== null && !Number.isNaN(at.getTime()))) &&
    (kind !== "shift" || (/^-?\d+$/.test(shift.trim()) && Number(shift) !== 0)) &&
    (kind !== "offset" || chosen.every((p) => isUint(offsets[p] ?? "")));

  const target = (): OffsetResetTarget => {
    if (kind === "timestamp") return { kind, timestamp: at!.toISOString() };
    if (kind === "shift") return { kind, shift: Number(shift) };
    if (kind === "offset") return { kind, offsets: Object.fromEntries(chosen.map((p) => [String(p), Number(offsets[p])])) };
    return { kind };
  };

  const run = async (work: () => Promise<void>) => {
    setBusy(true);
    setErr(null);
    try {
      await work();
    } catch (e) {
      setErr(toApiError(e));
    }
    setBusy(false);
  };
  const submit = (e: FormEvent) => {
    e.preventDefault();
    if (!valid) return;
    void run(async () => {
      // A fresh key per plan: the form may be changed and planned again after discarding.
      const reset = await api.createOffsetReset(
        ws,
        { clusterId, group: group.groupId, topic, ...(excluded.length ? { partitions: chosen } : {}), target: target(), reason: reason.trim() },
        newIdempotencyKey(),
      );
      setPlanned(reset);
      await qc.invalidateQueries({ queryKey: ["offset-resets"] });
    });
  };

  if (planned) {
    return (
      <div className="mt-4 space-y-4">
        <OffsetResetPlanTable plan={planned.plan} />
        <p className="text-sm text-muted">The request is saved as pending. Nothing changes until it is approved, and it is applied only while the group has no members.</p>
        <FormError error={err} />
        <DialogFooter>
          <Button
            disabled={busy}
            onClick={() =>
              void run(async () => {
                await api.cancelOffsetReset(ws, planned.id);
                setPlanned(null);
                await qc.invalidateQueries({ queryKey: ["offset-resets"] });
              })
            }
          >
            Discard
          </Button>
          <Button
            variant="primary"
            disabled={busy}
            onClick={() => {
              onClose();
              void navigate(`/w/${encodeURIComponent(ws)}/offset-resets/${encodeURIComponent(planned.id)}`);
            }}
          >
            Review request
          </Button>
        </DialogFooter>
      </div>
    );
  }

  const label = "mb-1 block text-sm font-medium";
  return (
    <form onSubmit={submit} className="mt-4 space-y-4" noValidate autoComplete="off">
      <div>
        <span className={label}>Topic</span>
        <Select
          label="Topic"
          className="w-full"
          value={topic}
          options={topics.map((t) => ({ value: t, label: t }))}
          onValueChange={(t) => {
            setTopic(t);
            setExcluded([]);
            setOffsets({});
          }}
        />
      </div>
      <fieldset className="rounded-md border border-border p-3">
        <legend className="px-1 text-sm font-medium">Partitions</legend>
        <div className="flex flex-wrap gap-x-4 gap-y-1 text-sm">
          {partitions.map((p) => (
            <label key={p} className="flex items-center gap-2">
              <input type="checkbox" checked={!excluded.includes(p)} onChange={(e) => setExcluded(e.target.checked ? excluded.filter((x) => x !== p) : [...excluded, p])} /> Partition {p}
            </label>
          ))}
        </div>
      </fieldset>
      <div>
        <span className={label}>Move to</span>
        <Select label="Move to" className="w-full" value={kind} options={KINDS} onValueChange={(v) => setKind(v as Kind)} />
      </div>
      {kind === "timestamp" ? (
        <div>
          <label htmlFor={ids.time} className={label}>
            Time (your local time)
          </label>
          <Input id={ids.time} type="datetime-local" step={1} value={time} onChange={(e) => setTime(e.target.value)} />
        </div>
      ) : null}
      {kind === "shift" ? (
        <div>
          <label htmlFor={ids.shift} className={label}>
            Records to move (negative reads again)
          </label>
          <Input id={ids.shift} className="num" type="number" value={shift} onChange={(e) => setShift(e.target.value)} />
        </div>
      ) : null}
      {kind === "offset" ? (
        <div className="grid grid-cols-3 gap-3">
          {chosen.map((p) => (
            <label key={p} className="text-sm font-medium">
              Offset for partition {p}
              <Input className="num mt-1" type="number" min={0} value={offsets[p] ?? ""} onChange={(e) => setOffsets({ ...offsets, [p]: e.target.value })} />
            </label>
          ))}
        </div>
      ) : null}
      <div>
        <label htmlFor={ids.reason} className={label}>
          Reason
        </label>
        <Input id={ids.reason} value={reason} maxLength={500} onChange={(e) => setReason(e.target.value)} />
      </div>
      {cluster && !cluster.isSandbox ? <p className="text-sm text-warn">This is a production cluster. The reset needs an admin to approve it and a typed confirmation.</p> : null}
      {group.members.length > 0 ? <p className="text-sm text-warn">The group has {group.members.length} active members. Stop them before the reset is approved.</p> : null}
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
  );
}

export function OffsetResetDialog({ ws, clusterId, group, open, onClose }: { ws: string; clusterId: string; group: ConsumerGroupDetail; open: boolean; onClose: () => void }) {
  return (
    <Dialog open={open} onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-h-[calc(100vh-2rem)] overflow-y-auto">
        <DialogTitle>Reset offsets</DialogTitle>
        <DialogDescription>
          Move where <code className="font-mono break-all">{group.groupId}</code> reads from. You will see what is skipped or read again before anything changes.
        </DialogDescription>
        <ResetForm ws={ws} clusterId={clusterId} group={group} onClose={onClose} />
      </DialogContent>
    </Dialog>
  );
}
