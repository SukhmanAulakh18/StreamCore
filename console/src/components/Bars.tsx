import type { ReactNode } from "react";
import { cn } from "@/lib/utils";

/**
 * Inline horizontal bar for comparing a value with its siblings (partition skew, per-partition lag).
 * Purely decorative next to the number it sits beside, so it is aria-hidden; the number is the data.
 */
export function Bar({ value, max, tone = "accent", className }: { value: number; max: number; tone?: "accent" | "warn" | "danger"; className?: string }) {
  const pct = max > 0 ? Math.max(0, Math.min(100, (value / max) * 100)) : 0;
  const fill = tone === "warn" ? "bg-warn" : tone === "danger" ? "bg-danger" : "bg-accent";
  return (
    <span aria-hidden className={cn("block h-1.5 w-full overflow-hidden rounded-full bg-surface-3", className)}>
      <span className={cn("block h-full rounded-full", fill)} style={{ width: `${pct === 0 ? 0 : Math.max(pct, 2)}%` }} />
    </span>
  );
}

/** A compact stat for summary strips: label above, tabular value below. */
export function Stat({ label, children, tone }: { label: string; children: ReactNode; tone?: "warn" | "danger" | "ok" }) {
  return (
    <div className="min-w-0">
      <dt className="text-xs font-medium text-muted">{label}</dt>
      <dd className={cn("num mt-0.5 truncate text-xl font-semibold tracking-tight", tone === "warn" && "text-warn", tone === "danger" && "text-danger", tone === "ok" && "text-ok")}>
        {children}
      </dd>
    </div>
  );
}

export function StatStrip({ children, className }: { children: ReactNode; className?: string }) {
  return <dl className={cn("card grid grid-cols-2 gap-x-6 gap-y-4 px-5 py-4 sm:grid-cols-4", className)}>{children}</dl>;
}
