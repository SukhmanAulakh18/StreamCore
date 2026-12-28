import type { HTMLAttributes, TdHTMLAttributes, ThHTMLAttributes } from "react";
import { cn } from "@/lib/utils";

/**
 * With {@code stack}, a table that is short of room shows each row as a card (see index.css), so no column or action is
 * off to the side. Give each cell its column name in {@code data-label}. The explicit roles keep the table semantics
 * that some browsers drop once the elements stop being displayed as a table.
 */
export function Table({ className, stack, ...props }: HTMLAttributes<HTMLTableElement> & { stack?: boolean }) {
  // relative: keeps absolutely placed children (sr-only text) inside the scroll box instead of widening the page.
  return (
    <div className={cn("scroll-cue relative overflow-x-auto rounded-xl border border-border bg-surface", stack && "stack-box")}>
      <table role="table" className={cn("w-full border-collapse text-sm", stack && "stacked", className)} {...props} />
    </div>
  );
}
export const THead = (p: HTMLAttributes<HTMLTableSectionElement>) => <thead role="rowgroup" {...p} />;
export const TBody = (p: HTMLAttributes<HTMLTableSectionElement>) => <tbody role="rowgroup" {...p} />;
export function TR({ className, ...props }: HTMLAttributes<HTMLTableRowElement>) {
  return <tr role="row" className={cn("border-b border-border transition-colors last:border-b-0 hover:bg-surface-2/60", className)} {...props} />;
}
export function TH({ className, ...props }: ThHTMLAttributes<HTMLTableCellElement>) {
  return (
    <th
      role="columnheader"
      className={cn("border-b border-border bg-surface-2/70 px-3.5 py-2 text-left text-xs font-medium whitespace-nowrap text-muted", className)}
      {...props}
    />
  );
}
export function TD({ className, ...props }: TdHTMLAttributes<HTMLTableCellElement>) {
  return <td role="cell" className={cn("px-3.5 py-2.5 align-middle", className)} {...props} />;
}
