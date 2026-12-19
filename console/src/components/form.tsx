import { useId, type ReactNode } from "react";
import { ApiError } from "@/api/client";
import { Input } from "@/components/ui/input";

/** Label + input + inline error, wired with ids so screen readers announce the message. */
export function Field({
  label,
  error,
  hint,
  className,
  ...input
}: {
  label: string;
  error?: string | undefined;
  hint?: ReactNode;
} & Omit<React.InputHTMLAttributes<HTMLInputElement>, "id">) {
  const id = useId();
  const described = [error ? `${id}-e` : null, hint ? `${id}-h` : null].filter(Boolean).join(" ") || undefined;
  return (
    <div>
      <label htmlFor={id} className="mb-1 block text-sm font-medium">
        {label}
      </label>
      <Input id={id} aria-invalid={!!error} aria-describedby={described} className={className} {...input} />
      {hint ? (
        <p id={`${id}-h`} className="mt-1 text-sm text-muted">
          {hint}
        </p>
      ) : null}
      {error ? (
        <p id={`${id}-e`} className="mt-1 text-sm text-danger">
          {error}
        </p>
      ) : null}
    </div>
  );
}

/** A user-facing sentence for an API failure (the server's title and detail, plus 403/429 specifics). */
export function errorMessage(e: unknown): string {
  if (!(e instanceof ApiError)) return "Something went wrong.";
  if (e.status === 429) return `Too many attempts, try again in ${e.retryAfter ?? 60} s.`;
  if (e.status === 403) return e.detail ?? "You do not have permission to do that. Ask a workspace admin to change your role.";
  return e.detail ? `${e.title}: ${e.detail}` : e.title;
}

export function FormError({ error }: { error: unknown }) {
  if (!error) return null;
  return (
    <p role="alert" className="text-sm text-danger">
      {errorMessage(error)}
    </p>
  );
}

export function toApiError(e: unknown): ApiError {
  return e instanceof ApiError ? e : new ApiError({ status: 0, title: "Request failed" });
}
