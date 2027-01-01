import { useId, useState } from "react";
import { FormError } from "@/components/form";
import { IconShield } from "@/components/icons";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";

/** Approving what only touches a sandbox: one confirmation dialog. `noun` is what is approved, such as "replay". */
export function ApproveSandbox({ noun, description, busy, error, onApprove }: { noun: string; description: string; busy: boolean; error: unknown; onApprove: () => Promise<unknown> }) {
  const [open, setOpen] = useState(false);
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <Button variant="primary">Approve…</Button>
      </DialogTrigger>
      <DialogContent>
        <DialogTitle>Approve this {noun}?</DialogTitle>
        <DialogDescription>{description}</DialogDescription>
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

/** Approving into a production cluster: an admin types `expected` exactly. */
export function ApproveProduction({
  noun,
  nameLabel,
  what,
  expected,
  subject,
  isAdmin,
  busy,
  error,
  onApprove,
}: {
  noun: string;
  nameLabel: string;
  what: string;
  expected: string;
  /** What is a production cluster: "target" or "cluster". */
  subject: string;
  isAdmin: boolean;
  busy: boolean;
  error: unknown;
  onApprove: (typed: string) => void;
}) {
  const [typed, setTyped] = useState("");
  const id = useId();
  const match = typed === expected; // case-sensitive, exact
  return (
    <div className="rounded-xl border-2 border-danger bg-surface p-5">
      <h3 className="flex items-center gap-2 text-base font-semibold text-danger">
        <IconShield className="size-4" />
        Approve production {noun}
      </h3>
      {isAdmin ? (
        <p className="mt-1 text-sm">
          To confirm, type the {what} <code className="font-mono font-semibold">{expected}</code> exactly.
        </p>
      ) : (
        <p className="mt-1 text-sm text-muted">
          The {subject} is a production cluster. Only workspace admins can approve a production {noun}: ask an admin to open this page and approve it.
        </p>
      )}
      <label htmlFor={id} className="mt-3 mb-1 block text-sm font-medium">
        {nameLabel}
      </label>
      <Input id={id} className="max-w-md font-mono" value={typed} disabled={!isAdmin} autoComplete="off" spellCheck={false} onChange={(e) => setTyped(e.target.value)} />
      <div className="mt-3 flex items-center gap-3">
        <Button variant="danger" disabled={!isAdmin || !match || busy} onClick={() => onApprove(typed)}>
          {busy ? "Approving…" : `Approve production ${noun}`}
        </Button>
      </div>
      <div className="mt-2">
        <FormError error={error} />
      </div>
    </div>
  );
}
