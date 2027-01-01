import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { api } from "@/api/client";
import type { TotpSecret } from "@/api/types";
import { PasskeysSection } from "@/components/PasskeysSection";
import { QrCode } from "@/components/QrCode";
import { Field, FormError, toApiError } from "@/components/form";
import { ShowOnce } from "@/components/ShowOnce";
import { Button } from "@/components/ui/button";

type Panel = "idle" | "replace" | "regenerate" | "disable";

/** The TOTP second factor (ADR-0029). Secrets and recovery codes live only in this component's state. */
export function TotpSection({ hasPassword }: { hasPassword: boolean }) {
  const qc = useQueryClient();
  const status = useQuery({ queryKey: ["totp"], queryFn: ({ signal }) => api.getTotp(signal), retry: false });
  const [panel, setPanel] = useState<Panel>("idle");
  const [secret, setSecret] = useState<TotpSecret | null>(null);
  const [codes, setCodes] = useState<string[] | null>(null);
  const [code, setCode] = useState("");
  const [password, setPassword] = useState("");
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);

  const open = (p: Panel) => {
    setPanel(p);
    setCode("");
    setPassword("");
    setErr(null);
    setCodes(null);
  };
  const action = useMutation({
    mutationFn: async (kind: "start" | "confirm" | "regenerate" | "disable") => {
      if (kind === "start") {
        setSecret(await api.enrolTotp(code.trim() ? { code: code.trim() } : {}));
        open("idle");
      } else if (kind === "disable") {
        await api.disableTotp(hasPassword ? { password, code: code.trim() } : { code: code.trim() });
        open("idle");
      } else {
        const r = kind === "confirm" ? await api.confirmTotp(code.trim()) : await api.regenerateRecoveryCodes(code.trim());
        setSecret(null);
        open("idle");
        setCodes(r.recoveryCodes);
      }
      // Confirming can lift a workspace's "second factor required" refusal, so everything is read again.
      if (kind !== "start") await qc.invalidateQueries();
    },
    onError: (e) => setErr(toApiError(e)),
  });
  const run = (kind: "start" | "confirm" | "regenerate" | "disable") => (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    action.mutate(kind);
  };
  const general = err && err.fieldErrors.length === 0 ? err : null;
  const codeField = (label: string) => (
    <Field label={label} name="code" autoComplete="one-time-code" required maxLength={40} value={code} error={err?.fieldMessage("code")} onChange={(e) => setCode(e.target.value)} />
  );
  const enabled = status.data?.enabled;

  return (
    <section className="mt-10 max-w-lg space-y-3 text-sm" aria-label="Second factor">
      <h2 className="text-base font-semibold">Second factor</h2>
      {status.isError ? <FormError error={status.error} /> : null}
      {codes ? (
        <ShowOnce
          label="Recovery codes"
          value={codes.join("\n")}
          rows={10}
          copyLabel="Copy codes"
          warning="Store these now; they are not shown again. Each signs you in once if you lose your authenticator."
        />
      ) : null}
      {secret ? (
        <form onSubmit={run("confirm")} className="space-y-3">
          <p>Scan this with an authenticator app, or enter the secret by hand.</p>
          <QrCode text={secret.otpauthUri} label="QR code for your authenticator app" />
          <ShowOnce label="Secret" value={secret.secret} copyLabel="Copy secret" />
          <ShowOnce
            label="Setup address"
            value={secret.otpauthUri}
            rows={3}
            copyLabel="Copy address"
            warning="Add the secret to an authenticator app (SHA-1, 6 digits, 30 seconds), or give apps that take one the setup address, which holds the same secret. Keep both private, then enter the code the app shows."
          />
          {codeField("Code from the app")}
          <FormError error={general} />
          <div className="flex gap-2">
            <Button type="submit" variant="primary" disabled={action.isPending || !code.trim()}>
              Turn on
            </Button>
            <Button type="button" onClick={() => { setSecret(null); open("idle"); }}>
              Cancel
            </Button>
          </div>
        </form>
      ) : enabled ? (
        <>
          <p>
            On. {status.data?.recoveryCodesRemaining} recovery codes left.
          </p>
          {panel === "idle" ? (
            <div className="flex flex-wrap gap-2">
              <Button onClick={() => open("replace")}>Replace authenticator</Button>
              <Button onClick={() => open("regenerate")}>New recovery codes</Button>
              <Button onClick={() => open("disable")}>Turn off</Button>
            </div>
          ) : (
            <form onSubmit={run(panel === "replace" ? "start" : panel)} className="max-w-sm space-y-3">
              {panel === "disable" && hasPassword ? (
                <Field label="Password" type="password" name="password" autoComplete="current-password" required maxLength={128} value={password} error={err?.fieldMessage("password")} onChange={(e) => setPassword(e.target.value)} />
              ) : null}
              {codeField(panel === "regenerate" ? "Code from the app" : "Code from the app, or a recovery code")}
              <FormError error={general} />
              <div className="flex gap-2">
                <Button type="submit" variant="primary" disabled={action.isPending || !code.trim() || (panel === "disable" && hasPassword && !password)}>
                  {panel === "disable" ? "Turn off second factor" : panel === "replace" ? "Continue" : "Make new codes"}
                </Button>
                <Button type="button" onClick={() => open("idle")}>
                  Cancel
                </Button>
              </div>
            </form>
          )}
          <PasskeysSection />
        </>
      ) : status.data ? (
        <>
          <p className="text-muted">Off. A code from an authenticator app is then asked for after your password.</p>
          <FormError error={general} />
          <Button disabled={action.isPending} onClick={() => { open("idle"); action.mutate("start"); }}>
            Set up authenticator
          </Button>
        </>
      ) : null}
    </section>
  );
}
