import type { ComponentProps } from "react";
import { AlertTriangle, ArrowLeft, Check, ChevronDown, FlaskConical, History, Inbox, KeyRound, ListTree, Mail, Server, Settings, ShieldAlert, ShieldCheck, Stethoscope, Users, X } from "lucide-react";

/** Interface icons come from lucide-react (ISC). Decorative: lucide marks its SVGs aria-hidden unless given a label. */
type P = ComponentProps<typeof Check>;
const base = { size: 16, strokeWidth: 1.75, absoluteStrokeWidth: false } as const;
const wrap = (C: typeof Check) => (p: P) => <C {...base} {...p} />;

export const IconClusters = wrap(Server);
export const IconReplay = wrap(History);
export const IconLab = wrap(FlaskConical);
export const IconSettings = wrap(Settings);
export const IconDiagnostics = wrap(Stethoscope);
export const IconMembers = wrap(Users);
export const IconMail = wrap(Mail);
export const IconKey = wrap(KeyRound);
export const IconAudit = wrap(ShieldCheck);
export const IconChevron = wrap(ChevronDown);
export const IconCheck = wrap(Check);
export const IconX = wrap(X);
export const IconAlert = wrap(AlertTriangle);
export const IconShield = wrap(ShieldAlert);
export const IconInbox = wrap(Inbox);
export const IconTopic = wrap(ListTree);
export const IconBack = wrap(ArrowLeft);

/** The StreamCore mark: three offset log segments flowing into a committed node. */
export function LogoMark({ size = 24, className }: { size?: number; className?: string }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" className={className} aria-hidden="true" focusable="false">
      <rect width="24" height="24" rx="4" fill="var(--accent)" />
      <g stroke="var(--accent-fg)" strokeWidth="2" strokeLinecap="round" fill="none">
        <path d="M5.5 8h6" opacity=".55" />
        <path d="M5.5 12h9" opacity=".8" />
        <path d="M5.5 16h12" />
      </g>
      <circle cx="18.2" cy="8" r="1.7" fill="var(--accent-fg)" />
    </svg>
  );
}

export function Wordmark({ className }: { className?: string }) {
  return (
    <span className={className}>
      <span className="font-semibold">Stream</span>
      <span className="font-semibold text-muted">Core</span>
    </span>
  );
}
