import type { ReactNode } from "react";

/** Centered card for login, register and invite screens (no workspace chrome). */
export function AuthLayout({ title, sub, children }: { title: string; sub?: ReactNode; children: ReactNode }) {
  return (
    <main className="mx-auto flex min-h-screen max-w-sm flex-col justify-center px-4 py-10">
      <div className="mb-6 flex items-center gap-2 font-semibold tracking-tight">
        <span aria-hidden className="inline-block h-4 w-4 rounded-sm bg-accent" />
        StreamCore
      </div>
      <div className="rounded-lg border border-border bg-surface p-5">
        <h1 className="text-xl font-semibold tracking-tight">{title}</h1>
        {sub ? <p className="mt-1 text-sm text-muted">{sub}</p> : null}
        <div className="mt-5">{children}</div>
      </div>
    </main>
  );
}
