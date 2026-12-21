import type { SelectHTMLAttributes } from "react";
import { cn } from "@/lib/utils";

// Native <select> on purpose: Radix Select injects a <style> element at runtime, which the
// control plane's CSP (style-src 'self') would block. Native is also fully keyboard accessible.
export function Select({
  value,
  onValueChange,
  options,
  label,
  className,
  ...rest
}: {
  value: string;
  onValueChange: (v: string) => void;
  options: { value: string; label: string }[];
  label: string;
} & Omit<SelectHTMLAttributes<HTMLSelectElement>, "value" | "onChange" | "aria-label">) {
  return (
    <select
      aria-label={label}
      value={value}
      onChange={(e) => onValueChange(e.target.value)}
      className={cn("h-9 min-w-24 cursor-pointer rounded-md border border-border-strong/70 bg-surface px-2.5 text-sm text-fg shadow-sm hover:border-border-strong num", className)}
      {...rest}
    >
      {options.map((o) => (
        <option key={o.value} value={o.value}>
          {o.label}
        </option>
      ))}
    </select>
  );
}
