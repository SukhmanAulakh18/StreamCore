import type { ReactNode } from "react";
import { ApiError } from "@/api/client";
import { Button } from "@/components/ui/button";

export function Loading({ label = "Loading" }: { label?: string }) {
  return (
    <div role="status" aria-live="polite" className="space-y-2 py-2">
      <span className="sr-only">{label}…</span>
      {[0, 1, 2].map((i) => (
        <div key={i} className="skeleton h-8 w-full" aria-hidden />
      ))}
    </div>
  );
}

export function ErrorState({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  const e = error instanceof ApiError ? error : null;
  const title = e ? e.title : "Something went wrong";
  const detail = e?.detail ?? (e ? undefined : error instanceof Error ? error.message : undefined);
  const hint =
    e?.status === 502
      ? "The control plane is running, but it could not reach Kafka for this cluster. Check the bootstrap servers with Test connection."
      : e?.status === 0
        ? "Is the control plane running on port 8080?"
        : e?.status === 403
          ? "Your role in this workspace does not allow this. Ask a workspace admin to change it."
          : undefined;
  return (
    <div role="alert" className="rounded-lg border border-danger/40 bg-danger-soft p-4 text-sm">
      <p className="font-medium text-danger">
        {title}
        {e && e.status > 0 ? <span className="num ml-2 text-xs">HTTP {e.status}</span> : null}
      </p>
      {detail ? <p className="mt-1 text-fg">{detail}</p> : null}
      {hint ? <p className="mt-1 text-muted">{hint}</p> : null}
      {onRetry ? (
        <Button size="sm" className="mt-3" onClick={onRetry}>
          Retry
        </Button>
      ) : null}
    </div>
  );
}

export function EmptyState({ title, children }: { title: string; children?: ReactNode }) {
  return (
    <div className="rounded-lg border border-dashed border-border px-6 py-10 text-center">
      <p className="font-medium">{title}</p>
      {children ? <div className="mx-auto mt-2 max-w-prose text-sm text-muted">{children}</div> : null}
    </div>
  );
}

export function PageHeader({ title, children, sub }: { title: ReactNode; sub?: ReactNode; children?: ReactNode }) {
  return (
    <div className="mb-4 flex flex-wrap items-end justify-between gap-3">
      <div className="min-w-0">
        <h1 className="truncate text-xl font-semibold tracking-tight">{title}</h1>
        {sub ? <p className="mt-0.5 text-sm text-muted">{sub}</p> : null}
      </div>
      <div className="flex items-center gap-2">{children}</div>
    </div>
  );
}
