import type { SVGProps } from "react";

/** Authored inline icons: 16px grid, 1.5 stroke, round caps. Decorative by default (aria-hidden). */
function Svg({ children, ...p }: SVGProps<SVGSVGElement>) {
  return (
    <svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" focusable="false" {...p}>
      {children}
    </svg>
  );
}

export const IconClusters = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <rect x="2" y="2.5" width="12" height="4.5" rx="1.2" />
    <rect x="2" y="9" width="12" height="4.5" rx="1.2" />
    <path d="M4.5 4.75h.01M4.5 11.25h.01" />
  </Svg>
);
export const IconReplay = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="M2.5 8a5.5 5.5 0 1 0 1.8-4.07" />
    <path d="M2.5 2.5v3h3" />
    <path d="M6.8 6v4l3-2z" />
  </Svg>
);
export const IconLab = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="M6 2h4M6.7 2v4.3L3 12.6c-.5.9.1 1.9 1.1 1.9h7.8c1 0 1.6-1 1.1-1.9L9.3 6.3V2" />
    <path d="M4.8 10h6.4" />
  </Svg>
);
export const IconMembers = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <circle cx="6" cy="5.5" r="2.3" />
    <path d="M1.8 13c.3-2.3 2-3.5 4.2-3.5s3.9 1.2 4.2 3.5" />
    <path d="M10.5 3.5a2.3 2.3 0 0 1 0 4M12 9.7c1.3.5 2.1 1.5 2.3 3.3" />
  </Svg>
);
export const IconMail = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <rect x="2" y="3.5" width="12" height="9" rx="1.5" />
    <path d="m2.5 4.5 5.5 4 5.5-4" />
  </Svg>
);
export const IconKey = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <circle cx="5.2" cy="10.8" r="2.7" />
    <path d="m7.2 8.8 6-6M11 5l1.7 1.7M9.5 6.5l1.2 1.2" />
  </Svg>
);
export const IconAudit = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="M8 1.8 13 3.6v4.1c0 3-2.1 5.2-5 6.5-2.9-1.3-5-3.5-5-6.5V3.6z" />
    <path d="m5.8 8 1.7 1.7L10.5 6.6" />
  </Svg>
);
export const IconChevron = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="m4.5 6.5 3.5 3.5 3.5-3.5" />
  </Svg>
);
export const IconCheck = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="m3.5 8.5 3 3 6-7" />
  </Svg>
);
export const IconX = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="m4 4 8 8M12 4l-8 8" />
  </Svg>
);
export const IconAlert = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="M8 2.2 14.3 13H1.7z" />
    <path d="M8 6.5v3M8 11.3h.01" />
  </Svg>
);
export const IconShield = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="M8 1.8 13 3.6v4.1c0 3-2.1 5.2-5 6.5-2.9-1.3-5-3.5-5-6.5V3.6z" />
    <path d="M8 5.6v3M8 10.6h.01" />
  </Svg>
);
export const IconInbox = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="M2 9.5 3.7 3.7A1 1 0 0 1 4.7 3h6.6a1 1 0 0 1 1 .7L14 9.5V12a1 1 0 0 1-1 1H3a1 1 0 0 1-1-1z" />
    <path d="M2 9.5h3.2l.8 1.5h4l.8-1.5H14" />
  </Svg>
);
export const IconTopic = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="M2 4.5h9M2 8h12M2 11.5h7" />
  </Svg>
);
export const IconBack = (p: SVGProps<SVGSVGElement>) => (
  <Svg {...p}>
    <path d="M13 8H3M7 4 3 8l4 4" />
  </Svg>
);

/** The StreamCore mark: three offset log segments flowing into a committed node. */
export function LogoMark({ size = 24, className }: { size?: number; className?: string }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" className={className} aria-hidden="true" focusable="false">
      <rect width="24" height="24" rx="6.5" fill="var(--accent)" />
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
