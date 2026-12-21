import { cva, type VariantProps } from "class-variance-authority";
import type { HTMLAttributes } from "react";
import { cn } from "@/lib/utils";

const badgeVariants = cva("inline-flex items-center gap-1.5 rounded-full px-2 py-0.5 text-xs font-medium leading-4 whitespace-nowrap ring-1 ring-inset", {
  variants: {
    tone: {
      neutral: "bg-surface-2 text-fg ring-border",
      accent: "bg-accent-soft text-accent ring-accent/25",
      ok: "bg-ok-soft text-ok ring-ok/25",
      warn: "bg-warn-soft text-warn ring-warn/30",
      danger: "bg-danger-soft text-danger ring-danger/30",
      sandbox: "bg-sandbox-soft text-sandbox ring-sandbox/30",
    },
  },
  defaultVariants: { tone: "neutral" },
});

export type BadgeTone = NonNullable<VariantProps<typeof badgeVariants>["tone"]>;

/** `dot` adds a status dot so state never depends on colour alone (the label is always text). */
export function Badge({ className, tone, dot, children, ...props }: HTMLAttributes<HTMLSpanElement> & VariantProps<typeof badgeVariants> & { dot?: boolean }) {
  return (
    <span className={cn(badgeVariants({ tone }), className)} {...props}>
      {dot ? <span aria-hidden className="size-1.5 shrink-0 rounded-full bg-current" /> : null}
      {children}
    </span>
  );
}
