import { useQueryClient } from "@tanstack/react-query";
import { useId, useState, type FormEvent, type ReactNode } from "react";
import { api } from "@/api/client";
import type { Cluster, ClusterCreate, ClusterCredentials, ClusterUpdate, CredentialSummary, SaslMechanism, SecurityProtocol } from "@/api/types";
import { toApiError } from "@/components/form";
import { Button } from "@/components/ui/button";
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Select } from "@/components/ui/select";
import { useCan, useWs } from "@/lib/workspace";

export const PROTOCOLS: SecurityProtocol[] = ["PLAINTEXT", "SSL", "SASL_PLAINTEXT", "SASL_SSL"];
const MECHANISMS: SaslMechanism[] = ["PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512"];
export const usesSasl = (p: SecurityProtocol) => p.startsWith("SASL_");
export const usesTls = (p: SecurityProtocol) => p === "SSL" || p === "SASL_SSL";

/** Human text for what is stored; never contains a secret. */
export function describeCredentials(s: CredentialSummary | null): string {
  if (!s) return "none";
  const parts: string[] = [];
  if (s.saslMechanism) parts.push(`SASL ${s.saslMechanism}${s.saslUsername ? ` as user ${s.saslUsername}` : ""}`);
  if (s.tlsCa) parts.push("custom CA");
  if (s.tlsClientCert) parts.push("client certificate");
  return parts.length ? parts.join(", ") : "none";
}

export interface CredentialFields {
  mechanism: SaslMechanism;
  username: string;
  password: string;
  caPem: string;
  clientCertPem: string;
  clientKeyPem: string;
  clientKeyPassword: string;
}
export const emptyCredentialFields = (): CredentialFields => ({
  mechanism: "SCRAM-SHA-512",
  username: "",
  password: "",
  caPem: "",
  clientCertPem: "",
  clientKeyPem: "",
  clientKeyPassword: "",
});

/** Only what the protocol uses and the user filled in; undefined when there is nothing to send. */
export function buildCredentials(p: SecurityProtocol, f: CredentialFields): ClusterCredentials | undefined {
  const out: ClusterCredentials = {};
  if (usesSasl(p)) out.sasl = { mechanism: f.mechanism, username: f.username, password: f.password };
  if (usesTls(p)) {
    const tls: NonNullable<ClusterCredentials["tls"]> = {};
    if (f.caPem.trim()) tls.caPem = f.caPem;
    if (f.clientCertPem.trim()) tls.clientCertPem = f.clientCertPem;
    if (f.clientKeyPem.trim()) tls.clientKeyPem = f.clientKeyPem;
    if (f.clientKeyPassword) tls.clientKeyPassword = f.clientKeyPassword;
    if (Object.keys(tls).length) out.tls = tls;
  }
  return out.sasl || out.tls ? out : undefined;
}

export type CredMode = "keep" | "replace" | "clear";

export function buildCreateBody(v: { name: string; servers: string; protocol: SecurityProtocol; fields: CredentialFields; isSandbox?: boolean }): ClusterCreate {
  const credentials = buildCredentials(v.protocol, v.fields);
  return {
    name: v.name.trim(),
    bootstrapServers: v.servers.trim(),
    securityProtocol: v.protocol,
    ...(credentials ? { credentials } : {}),
    ...(v.isSandbox ? { isSandbox: true } : {}),
  };
}

/** PATCH body: only changed fields; credentials only when replaced, `clearCredentials` when removed. */
export function buildUpdateBody(
  cluster: Cluster,
  v: { name: string; servers: string; protocol: SecurityProtocol; mode: CredMode; fields: CredentialFields; isSandbox?: boolean },
): ClusterUpdate {
  const body: ClusterUpdate = {};
  if (v.name.trim() !== cluster.name) body.name = v.name.trim();
  if (v.servers.trim() !== cluster.bootstrapServers) body.bootstrapServers = v.servers.trim();
  if (v.protocol !== cluster.securityProtocol) body.securityProtocol = v.protocol;
  if (v.isSandbox !== undefined && v.isSandbox !== cluster.isSandbox) body.isSandbox = v.isSandbox;
  if (v.mode === "clear") body.clearCredentials = true;
  else if (v.mode === "replace") {
    const credentials = buildCredentials(v.protocol, v.fields);
    if (credentials) body.credentials = credentials;
  }
  return body;
}

function Labeled({ label, children, hint }: { label: string; children: (id: string) => ReactNode; hint?: string }) {
  const id = useId();
  return (
    <div>
      <label htmlFor={id} className="mb-1 block text-sm font-medium">
        {label}
      </label>
      {children(id)}
      {hint ? <p className="mt-1 text-sm text-muted">{hint}</p> : null}
    </div>
  );
}

const area = "num h-24 w-full resize-y rounded-md border border-border bg-surface px-3 py-2 text-xs text-fg placeholder:text-muted";

function ClusterForm({ cluster, onClose }: { cluster?: Cluster | undefined; onClose: () => void }) {
  const ws = useWs();
  const qc = useQueryClient();
  const edit = !!cluster;
  const [name, setName] = useState(cluster?.name ?? "");
  const [servers, setServers] = useState(cluster?.bootstrapServers ?? "");
  const [protocol, setProtocol] = useState<SecurityProtocol>(cluster?.securityProtocol ?? "PLAINTEXT");
  const isAdmin = useCan("admin");
  const [isSandbox, setIsSandbox] = useState(cluster?.isSandbox ?? false);
  const hasStored = !!cluster?.credentialSummary;
  const [mode, setMode] = useState<CredMode>(edit && hasStored ? "keep" : "replace");
  // Secret inputs are never prefilled and this component unmounts on close, which drops them.
  const [fields, setFields] = useState<CredentialFields>(emptyCredentialFields);
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [busy, setBusy] = useState(false);
  const set = <K extends keyof CredentialFields>(k: K, v: CredentialFields[K]) => setFields((f) => ({ ...f, [k]: v }));

  const showCreds = mode === "replace";
  const saslOk = !usesSasl(protocol) || !showCreds || (fields.username.trim() !== "" && fields.password !== "");
  const body = edit ? buildUpdateBody(cluster, { name, servers, protocol, mode, fields, ...(isAdmin ? { isSandbox } : {}) }) : null;
  const canSubmit = !!name.trim() && !!servers.trim() && saslOk && (!edit || (body !== null && Object.keys(body).length > 0));

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      if (edit) await api.updateCluster(ws, cluster.id, body ?? {});
      else await api.createCluster(ws, buildCreateBody({ name, servers, protocol, fields, isSandbox: isAdmin && isSandbox }));
      await qc.invalidateQueries({ queryKey: ["clusters"] });
      await qc.invalidateQueries({ queryKey: ["cluster"] });
      setFields(emptyCredentialFields());
      onClose();
    } catch (e2) {
      setErr(toApiError(e2));
      setBusy(false);
    }
  };

  // 409 is a name clash; 422 is the host allowlist; 400 carries per-field messages.
  const nameError = err ? err.fieldMessage("name") ?? (err.status === 409 ? err.detail ?? "A cluster with this name already exists." : undefined) : undefined;
  const serversError = err
    ? err.fieldMessage("bootstrapServers") ?? (err.status === 422 ? err.detail ?? "A bootstrap host is not allowed." : undefined)
    : undefined;
  const general = err && !nameError && !serversError ? err : null;
  const nameId = useId();
  const serversId = useId();

  return (
    <form onSubmit={(e) => void submit(e)} className="mt-4 space-y-4" noValidate autoComplete="off">
      <div>
        <label htmlFor={nameId} className="mb-1 block text-sm font-medium">
          Name
        </label>
        <Input id={nameId} value={name} maxLength={100} required autoFocus onChange={(e) => setName(e.target.value)} aria-invalid={!!nameError} aria-describedby={nameError ? `${nameId}-e` : undefined} />
        {nameError ? (
          <p id={`${nameId}-e`} className="mt-1 text-sm text-danger">
            {nameError}
          </p>
        ) : null}
      </div>
      <div>
        <label htmlFor={serversId} className="mb-1 block text-sm font-medium">
          Bootstrap servers
        </label>
        <Input id={serversId} className="num" value={servers} maxLength={1000} required placeholder="kafka:9092" onChange={(e) => setServers(e.target.value)} aria-invalid={!!serversError} aria-describedby={`${serversId}-h`} />
        <p id={`${serversId}-h`} className={serversError ? "mt-1 text-sm text-danger" : "mt-1 text-sm text-muted"}>
          {serversError ?? "Comma-separated host:port list."}
        </p>
        {err?.status === 422 ? (
          <p className="mt-1 text-sm text-muted">
            Every host must be on the control plane&apos;s allowlist, which stops it being pointed at arbitrary internal addresses. Ask the operator to add the host, or use an allowed one such as <code className="num">kafka:9092</code> with the Docker Compose stack.
          </p>
        ) : null}
      </div>
      <Labeled label="Security protocol">
        {(id) => <Select id={id} label="Security protocol" value={protocol} options={PROTOCOLS.map((p) => ({ value: p, label: p }))} onValueChange={(v) => setProtocol(v as SecurityProtocol)} />}
      </Labeled>

      {isAdmin ? (
        <div className="rounded-md border border-border p-3 text-sm">
          <label className="flex items-center gap-2 font-medium">
            <input type="checkbox" checked={isSandbox} onChange={(e) => setIsSandbox(e.target.checked)} />
            Sandbox cluster
          </label>
          <p className="mt-1 text-muted">Replays and lab experiments target sandbox clusters by default. Mark only clusters whose consumers have no real side effects.</p>
        </div>
      ) : null}

      {edit && hasStored ? (
        <div className="rounded-md border border-border bg-surface-2 p-3 text-sm">
          <p>
            Stored credentials: <strong>{describeCredentials(cluster.credentialSummary)}</strong>
          </p>
          <p className="mt-1 text-muted">Credentials are write-only: they cannot be shown again, only replaced or removed.</p>
          <div className="mt-2 flex gap-2">
            {mode === "keep" ? (
              <>
                <Button type="button" size="sm" onClick={() => setMode("replace")}>
                  Replace credentials
                </Button>
                <Button type="button" size="sm" onClick={() => setMode("clear")}>
                  Remove credentials
                </Button>
              </>
            ) : (
              <Button type="button" size="sm" onClick={() => { setMode("keep"); setFields(emptyCredentialFields()); }}>
                Keep stored credentials
              </Button>
            )}
          </div>
          {mode === "clear" ? <p className="mt-2 text-warn">The stored credentials will be removed when you save.</p> : null}
        </div>
      ) : null}

      {showCreds && usesSasl(protocol) ? (
        <fieldset className="space-y-3 rounded-md border border-border p-3">
          <legend className="px-1 text-sm font-medium">SASL</legend>
          <Labeled label="Mechanism">
            {(id) => <Select id={id} label="SASL mechanism" value={fields.mechanism} options={MECHANISMS.map((m) => ({ value: m, label: m }))} onValueChange={(v) => set("mechanism", v as SaslMechanism)} />}
          </Labeled>
          <Labeled label="SASL username">
            {(id) => <Input id={id} name="sasl-username" autoComplete="off" maxLength={256} value={fields.username} onChange={(e) => set("username", e.target.value)} />}
          </Labeled>
          <Labeled label="SASL password">
            {(id) => <Input id={id} name="sasl-password" type="password" autoComplete="off" maxLength={1024} value={fields.password} onChange={(e) => set("password", e.target.value)} />}
          </Labeled>
        </fieldset>
      ) : null}

      {showCreds && usesTls(protocol) ? (
        <fieldset className="space-y-3 rounded-md border border-border p-3">
          <legend className="px-1 text-sm font-medium">TLS (optional)</legend>
          <Labeled label="CA certificates (PEM)" hint="Trust these instead of the JVM defaults.">
            {(id) => <textarea id={id} className={area} spellCheck={false} autoComplete="off" maxLength={65536} value={fields.caPem} onChange={(e) => set("caPem", e.target.value)} placeholder="-----BEGIN CERTIFICATE-----" />}
          </Labeled>
          <Labeled label="Client certificate (PEM)">
            {(id) => <textarea id={id} className={area} spellCheck={false} autoComplete="off" maxLength={65536} value={fields.clientCertPem} onChange={(e) => set("clientCertPem", e.target.value)} />}
          </Labeled>
          <Labeled label="Client private key (PKCS#8 PEM)" hint="Required with a client certificate.">
            {(id) => <textarea id={id} className={`${area} [-webkit-text-security:disc]`} spellCheck={false} autoComplete="off" maxLength={65536} value={fields.clientKeyPem} onChange={(e) => set("clientKeyPem", e.target.value)} />}
          </Labeled>
          <Labeled label="Client key password">
            {(id) => <Input id={id} type="password" autoComplete="off" maxLength={1024} value={fields.clientKeyPassword} onChange={(e) => set("clientKeyPassword", e.target.value)} />}
          </Labeled>
        </fieldset>
      ) : null}

      {general ? (
        <p role="alert" className="text-sm text-danger">
          {general.title}
          {general.detail ? `: ${general.detail}` : ""}
          {general.fieldErrors.map((f) => ` (${f.field}: ${f.message})`).join("")}
        </p>
      ) : null}
      <DialogFooter>
        <DialogClose asChild>
          <Button type="button">Cancel</Button>
        </DialogClose>
        <Button type="submit" variant="primary" disabled={busy || !canSubmit}>
          {edit ? (busy ? "Saving…" : "Save") : busy ? "Registering…" : "Register"}
        </Button>
      </DialogFooter>
    </form>
  );
}

export function ClusterDialog({ cluster, trigger }: { cluster?: Cluster | undefined; trigger: ReactNode }) {
  const [open, setOpen] = useState(false);
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>{trigger}</DialogTrigger>
      <DialogContent className="max-h-[calc(100vh-2rem)] overflow-y-auto">
        <DialogTitle>{cluster ? `Edit ${cluster.name}` : "Register cluster"}</DialogTitle>
        <DialogDescription>
          {cluster ? "Change the address, protocol or credentials. Unchanged fields stay as they are." : "Registering saves the address only. It does not connect; use Test connection afterwards."}
        </DialogDescription>
        <ClusterForm cluster={cluster} onClose={() => setOpen(false)} />
      </DialogContent>
    </Dialog>
  );
}
