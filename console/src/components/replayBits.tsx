import type { ReplayStatus } from "@/api/types";
import { Badge } from "@/components/ui/badge";

const TONE: Record<ReplayStatus, "neutral" | "accent" | "ok" | "warn" | "danger"> = {
  planned: "neutral",
  approved: "accent",
  running: "accent",
  succeeded: "ok",
  failed: "danger",
  cancelled: "warn",
  rejected: "warn",
  expired: "neutral",
};

export const REPLAY_STATUSES: ReplayStatus[] = ["planned", "approved", "running", "succeeded", "failed", "cancelled", "rejected", "expired"];

export const isActiveReplay = (s: ReplayStatus | undefined) => s === "approved" || s === "running";

export function ReplayStatusBadge({ status }: { status: ReplayStatus }) {
  return (
    <Badge tone={TONE[status]} dot>
      {status}
    </Badge>
  );
}

export function EnvBadge({ production }: { production: boolean }) {
  return production ? (
    <Badge tone="danger" dot>
      Production
    </Badge>
  ) : (
    <Badge tone="sandbox" dot>
      Sandbox
    </Badge>
  );
}
