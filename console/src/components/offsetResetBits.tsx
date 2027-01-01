import type { OffsetReset, OffsetResetStatus, OffsetResetTarget } from "@/api/types";
import { Badge } from "@/components/ui/badge";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { fmtInt } from "@/lib/utils";

const TONE: Record<OffsetResetStatus, "neutral" | "accent" | "ok" | "warn" | "danger"> = {
  pending: "neutral",
  approved: "accent",
  applied: "ok",
  failed: "danger",
  cancelled: "warn",
  rejected: "warn",
  expired: "neutral",
};

export const OFFSET_RESET_STATUSES = Object.keys(TONE) as OffsetResetStatus[];

export function OffsetResetStatusBadge({ status }: { status: OffsetResetStatus }) {
  return (
    <Badge tone={TONE[status]} dot>
      {status}
    </Badge>
  );
}

export function describeTarget(t: OffsetResetTarget): string {
  if (t.kind === "timestamp") return `first offset at or after ${t.timestamp ?? ""}`;
  if (t.kind === "shift") return `shift by ${t.shift ?? 0}`;
  if (t.kind === "offset") return "given offsets";
  return t.kind;
}

/** Per partition: where the group is, where it would go, and what that skips or reads again. */
export function OffsetResetPlanTable({ plan }: { plan: OffsetReset["plan"] }) {
  return (
    <div>
      <p className="mb-2 text-sm">
        <span className="num font-semibold">{fmtInt(plan.skipped)}</span> records skipped, <span className="num font-semibold">{fmtInt(plan.reread)}</span> read again.
      </p>
      <Table>
        <THead>
          <TR>
            <TH>Partition</TH>
            <TH className="text-right">Committed</TH>
            <TH className="text-right">New offset</TH>
            <TH className="text-right">Skipped</TH>
            <TH className="text-right">Read again</TH>
          </TR>
        </THead>
        <TBody>
          {plan.partitions.map((p) => (
            <TR key={p.partition}>
              <TD className="num">{p.partition}</TD>
              <TD className="num text-right">{p.currentOffset === null ? <span className="text-muted">none</span> : fmtInt(p.currentOffset)}</TD>
              <TD className="num text-right">{fmtInt(p.newOffset)}</TD>
              <TD className="num text-right">{fmtInt(p.skipped)}</TD>
              <TD className="num text-right">{fmtInt(p.reread)}</TD>
            </TR>
          ))}
        </TBody>
      </Table>
    </div>
  );
}
