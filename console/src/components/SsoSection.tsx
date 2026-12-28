import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { useSearchParams } from "react-router";
import { api } from "@/api/client";
import { browser, safeNext, ssoMessage } from "@/api/session";
import { errorMessage } from "@/components/form";
import { Button } from "@/components/ui/button";
import { docsUrl } from "@/lib/utils";

export function useIdentities() {
  return useQuery({ queryKey: ["identities"], queryFn: ({ signal }) => api.listIdentities(signal), retry: false });
}

/** Linked single sign-on identities (ADR-0029). Says so when none is configured. */
export function SsoSection() {
  const [params] = useSearchParams();
  const code = params.get("sso");
  const qc = useQueryClient();
  const [notice, setNotice] = useState<string | null>(null);
  const identities = useIdentities();
  const providers = useQuery({ queryKey: ["sso-providers"], queryFn: ({ signal }) => api.listSsoProviders(signal), retry: false });
  const link = useMutation({
    mutationFn: (id: string) => api.linkIdentity(id),
    onSuccess: (r) => {
      const path = safeNext(r.redirectUrl);
      if (path) browser.assign(path);
    },
    onError: (e) => setNotice(errorMessage(e)),
  });
  const unlink = useMutation({
    mutationFn: (id: string) => api.unlinkIdentity(id),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["identities"] }),
    onError: (e) => setNotice(errorMessage(e)),
  });
  const items = identities.data?.items ?? [];
  const configured = providers.data?.items ?? [];
  if (!items.length && !configured.length) {
    if (!providers.data) return null;
    return (
      <section className="mt-10 max-w-lg text-sm" aria-label="Single sign-on">
        <h2 className="mb-1 text-base font-semibold">Single sign-on</h2>
        <p className="text-muted">
          Single sign-on is not configured on this installation.{" "}
          <a href={docsUrl("auth/sso.md")} target="_blank" rel="noreferrer" className="text-accent underline">
            How an operator sets it up
          </a>
          .
        </p>
      </section>
    );
  }
  return (
    <section className="mt-10 max-w-lg text-sm" aria-label="Single sign-on">
      <h2 className="mb-3 text-base font-semibold">Single sign-on</h2>
      {code === "linked" ? (
        <p role="status" className="mb-3 text-ok">
          Identity linked.
        </p>
      ) : code ? (
        <p role="alert" className="mb-3 text-danger">
          {ssoMessage(code)}
        </p>
      ) : null}
      {notice ? (
        <p role="alert" className="mb-3 rounded-md border border-danger/40 bg-danger-soft px-3 py-2 text-danger">
          {notice}
        </p>
      ) : null}
      {items.length ? (
        <ul className="mb-3 space-y-2">
          {items.map((i) => (
            <li key={i.id} className="flex flex-wrap items-center justify-between gap-2">
              <span>
                {i.providerName} <span className="text-muted">{i.email}</span>
              </span>
              <Button size="sm" aria-label={`Unlink ${i.providerName}`} disabled={unlink.isPending} onClick={() => { setNotice(null); unlink.mutate(i.id); }}>
                Unlink
              </Button>
            </li>
          ))}
        </ul>
      ) : (
        <p className="mb-3 text-muted">No identity is linked.</p>
      )}
      <div className="flex flex-wrap gap-2">
        {configured.map((p) => (
          <Button key={p.id} disabled={link.isPending} onClick={() => { setNotice(null); link.mutate(p.id); }}>
            Link {p.displayName}
          </Button>
        ))}
      </div>
    </section>
  );
}
