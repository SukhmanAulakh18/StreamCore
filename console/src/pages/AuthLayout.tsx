import type { ReactNode } from "react";
import { LogoMark } from "@/components/icons";

/** Centered card for login, register and invite screens (no workspace chrome). */
export function AuthLayout({ title, sub, children }: { title: string; sub?: ReactNode; children: ReactNode }) {
  return (
    <main className="sc-enter mx-auto flex min-h-screen max-w-sm flex-col justify-center px-4 py-10">
      <div className="mb-7 flex flex-col items-center gap-3 text-center">
        <LogoMark size={44} />
        <div>
          <p className="text-xl tracking-tight" aria-label="StreamCore">
            <span aria-hidden>
              <span className="font-semibold">Stream</span>
              <span className="font-semibold text-accent">Core</span>
            </span>
          </p>
          <p className="mt-0.5 text-sm text-muted">Self-hosted control plane for Apache Kafka</p>
        </div>
      </div>
      <div className="card p-6 shadow-md">
        <h1 className="text-xl font-semibold tracking-tight">{title}</h1>
        {sub ? <p className="mt-1 text-sm text-muted">{sub}</p> : null}
        <div className="mt-5">{children}</div>
      </div>
    </main>
  );
}
