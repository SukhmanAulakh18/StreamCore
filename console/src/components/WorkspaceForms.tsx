import { useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";
import { useNavigate } from "react-router";
import { api } from "@/api/client";
import { Field, FormError, toApiError } from "@/components/form";
import { Button } from "@/components/ui/button";

export const SLUG_PATTERN = /^[a-z0-9][a-z0-9-]{2,39}$/;

/** Accented letters keep their base letter (é to e) instead of turning into hyphens. */
export const slugify = (s: string) =>
  s
    .normalize("NFD")
    .replace(/\p{M}/gu, "")
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+/, "")
    .slice(0, 40)
    .replace(/-+$/, "");

/** Creates a workspace and opens it. Rendered inside a dialog or the first-run screen. */
export function CreateWorkspaceForm({ onDone, onCancel }: { onDone?: () => void; onCancel?: () => void }) {
  const qc = useQueryClient();
  const navigate = useNavigate();
  const [name, setName] = useState("");
  const [slug, setSlug] = useState("");
  const [slugTouched, setSlugTouched] = useState(false);
  const [err, setErr] = useState<ReturnType<typeof toApiError> | null>(null);
  const [busy, setBusy] = useState(false);

  const slugInvalid = slug !== "" && !SLUG_PATTERN.test(slug);
  const slugError = slugInvalid
    ? "3 to 40 characters: lowercase letters, digits and hyphens, starting with a letter or digit."
    : err?.fieldMessage("slug") ?? (err?.status === 409 ? "This slug is taken." : undefined);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setErr(null);
    setBusy(true);
    try {
      const ws = await api.createWorkspace({ slug, name: name.trim() });
      await qc.invalidateQueries({ queryKey: ["me"] });
      onDone?.();
      navigate(`/w/${encodeURIComponent(ws.slug)}`);
    } catch (e2) {
      setErr(toApiError(e2));
      setBusy(false);
    }
  };
  const general = err && err.status !== 409 ? err : null;
  return (
    <form onSubmit={(e) => void submit(e)} className="space-y-4" noValidate>
      <Field
        label="Name"
        required
        autoFocus
        maxLength={100}
        value={name}
        error={err?.fieldMessage("name")}
        onChange={(e) => {
          setName(e.target.value);
          if (!slugTouched) setSlug(slugify(e.target.value));
        }}
      />
      <Field
        label="Slug"
        required
        className="num"
        maxLength={40}
        value={slug}
        error={slugError}
        hint="Used in URLs. It cannot be changed later."
        onChange={(e) => {
          setSlugTouched(true);
          setSlug(e.target.value);
        }}
      />
      <FormError error={general} fields={["name", "slug"]} />
      <div className="flex justify-end gap-2">
        {onCancel ? (
          <Button type="button" onClick={onCancel}>
            Cancel
          </Button>
        ) : null}
        <Button type="submit" variant="primary" disabled={busy || !name.trim() || !SLUG_PATTERN.test(slug)}>
          {busy ? "Creating…" : "Create workspace"}
        </Button>
      </div>
    </form>
  );
}
