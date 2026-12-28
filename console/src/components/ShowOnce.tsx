import { useId, useRef, useState } from "react";
import { Button } from "@/components/ui/button";

/**
 * Read-only field for a secret that the server will never show again (invite URL, API key).
 * The value lives only in the props of the open dialog; nothing here persists or logs it.
 */
export function ShowOnce({
  label,
  value,
  warning,
  rows = 2,
  copyLabel = "Copy",
}: {
  label: string;
  value: string;
  warning?: string;
  rows?: number;
  copyLabel?: string;
}) {
  const id = useId();
  const ref = useRef<HTMLTextAreaElement>(null);
  const [copied, setCopied] = useState<"yes" | "no" | null>(null);
  const copy = async () => {
    ref.current?.select();
    try {
      await navigator.clipboard.writeText(value);
      setCopied("yes");
    } catch {
      setCopied("no");
    }
  };
  return (
    <div>
      <label htmlFor={id} className="mb-1 block text-sm font-medium">
        {label}
      </label>
      <div className="flex flex-col items-start gap-2 sm:flex-row">
        <textarea
          id={id}
          ref={ref}
          readOnly
          rows={rows}
          value={value}
          autoComplete="off"
          spellCheck={false}
          onFocus={(e) => e.currentTarget.select()}
          className="num w-full min-w-0 resize-none [field-sizing:content] sm:flex-1 rounded-md border border-border bg-surface-2 px-3 py-1.5 text-sm break-all text-fg"
        />
        <Button type="button" onClick={() => void copy()}>
          {copied === "yes" ? "Copied" : copyLabel}
        </Button>
      </div>
      <p role="status" className="sr-only">
        {copied === "yes" ? "Copied to clipboard" : copied === "no" ? "Copy failed" : ""}
      </p>
      {copied === "no" ? <p className="mt-1 text-sm text-danger">Could not copy automatically. Select the text and copy it.</p> : null}
      {warning ? <p className="mt-2 rounded-md bg-warn-soft px-3 py-2 text-sm text-warn">{warning}</p> : null}
    </div>
  );
}
