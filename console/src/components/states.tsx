import { createContext, useContext, type ReactNode } from "react";
import { Link } from "react-router";
import { api, ApiError } from "@/api/client";
import { ssoStartPath } from "@/api/session";
import { useQuery } from "@tanstack/react-query";
import { isLocalhost, LOCALHOST_HINT, unreachableMessage } from "@/lib/clusters";
import { IconAlert, IconInbox } from "@/components/icons";
import { Button } from "@/components/ui/button";

export function Loading({ label = "Loading" }: { label?: string }) {
  return (
    <div role="status" aria-live="polite" className="card space-y-2.5 p-4">
      <span className="sr-only">{label}…</span>
      <div className="skeleton h-3.5 w-1/4" aria-hidden />
      {[0, 1, 2, 3].map((i) => (
        <div key={i} className="skeleton h-8 w-full" aria-hidden />
      ))}
    </div>
  );
}

/** The bootstrap servers of the cluster being viewed, so an unreachable cluster can be named. */
export const ClusterAddress = createContext<string | null>(null);

/** A refusal about how you signed in (not about your role): the server's own sentence and the way out of it. */
export const isSignInRefusal = (e: unknown): e is ApiError => e instanceof ApiError && e.status === 403 && /\/(mfa|sso)-required$/.test(e.type ?? "");

function SignInRefusalAction({ error }: { error: ApiError }) {
  const sso = error.type?.endsWith("/sso-required") === true;
  const providers = useQuery({ queryKey: ["sso-providers"], queryFn: ({ signal }) => api.listSsoProviders(signal), retry: false, enabled: sso });
  if (!sso) {
    return (
      <p className="mt-2">
        <Link to="/account" className="text-accent underline">
          Go to your Account page
        </Link>
      </p>
    );
  }
  return (
    <div className="mt-3 flex flex-wrap gap-2">
      {(providers.data?.items ?? []).map((p) => (
        <Button key={p.id} asChild size="sm">
          <a href={ssoStartPath(p.id)}>Sign in with {p.displayName}</a>
        </Button>
      ))}
    </div>
  );
}

export function ErrorState({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  const e = error instanceof ApiError ? error : null;
  const address = useContext(ClusterAddress);
  const unreachable = e?.type?.endsWith("/kafka-unavailable") === true && address !== null;
  const refusal = isSignInRefusal(error);
  const title = e ? e.title : "Something went wrong";
  const detail = e?.detail ?? (e ? undefined : error instanceof Error ? error.message : undefined);
  const hint = unreachable || refusal
    ? undefined
    : e?.status === 502
      ? "The control plane is running, but it could not reach Kafka for this cluster. Check the bootstrap servers with Test connection."
      : e?.status === 0
        ? "Is the control plane running on port 8080?"
        : e?.status === 403
          ? "Your role in this workspace does not allow this. Ask a workspace admin to change it."
          : undefined;
  return (
    <div role="alert" className="flex gap-3 rounded-xl border border-danger/40 bg-danger-soft p-4 text-sm">
      <IconAlert className="mt-0.5 size-4 shrink-0 text-danger" />
      <div className="min-w-0">
        <p className="font-semibold text-danger">
          {title}
          {e && e.status > 0 ? <span className="num ml-2 text-xs font-medium">HTTP {e.status}</span> : null}
        </p>
        {unreachable ? (
          <>
            <p className="mt-1 break-words text-fg">{unreachableMessage(address)}</p>
            {isLocalhost(address) ? <p className="mt-1 text-fg">{LOCALHOST_HINT}</p> : null}
            {detail ? (
              <details className="mt-1 text-muted">
                <summary className="cursor-pointer">Technical detail</summary>
                <p className="mt-1 break-words font-mono text-xs">{detail}</p>
              </details>
            ) : null}
          </>
        ) : detail ? (
          <p className="mt-1 text-fg">{detail}</p>
        ) : null}
        {refusal ? <SignInRefusalAction error={error} /> : null}
        {hint ? <p className="mt-1 text-muted">{hint}</p> : null}
        {onRetry ? (
          <Button size="sm" className="mt-3" onClick={onRetry}>
            Retry
          </Button>
        ) : null}
      </div>
    </div>
  );
}

export function EmptyState({ title, children }: { title: string; children?: ReactNode }) {
  return (
    <div className="rounded-xl border border-dashed border-border-strong bg-surface/60 px-6 py-12 text-center">
      <span className="mx-auto mb-3 grid size-10 place-items-center rounded-full bg-surface-2 text-muted">
        <IconInbox className="size-5" />
      </span>
      <p className="font-semibold">{title}</p>
      {children ? <div className="mx-auto mt-1.5 max-w-prose text-sm text-muted">{children}</div> : null}
    </div>
  );
}

export function PageHeader({ title, children, sub }: { title: ReactNode; sub?: ReactNode; children?: ReactNode }) {
  return (
    <div className="mb-5 flex flex-wrap items-end justify-between gap-3">
      <div className="min-w-0">
        <h1 className="truncate text-[1.55rem] leading-tight font-semibold tracking-tight">{title}</h1>
        {sub ? <p className="mt-1 text-sm text-muted">{sub}</p> : null}
      </div>
      <div className="flex flex-wrap items-center gap-2">{children}</div>
    </div>
  );
}

/** A short confirmation. The live region is always there, so that screen readers announce what appears in it. */
export function Status({ children, className }: { children: ReactNode; className?: string }) {
  return (
    <div role="status" aria-live="polite" className={children ? className : undefined}>
      {children ? <p className="rounded-md border border-border bg-surface-2 px-3 py-2 text-sm">{children}</p> : null}
    </div>
  );
}
