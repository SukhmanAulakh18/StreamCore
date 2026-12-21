// Inline SVG sparkline. All geometry is computed from numbers; no text from the server is injected.
export function Sparkline({
  values,
  label,
  width = 140,
  height = 32,
}: {
  values: (number | null)[];
  label: string;
  width?: number;
  height?: number;
}) {
  const pts = values.map((v) => (v === null ? 0 : v));
  const max = Math.max(1, ...pts);
  const n = pts.length;
  const pad = 3;
  const step = n > 1 ? (width - pad * 2) / (n - 1) : 0;
  const xy = pts.map((v, i) => [pad + i * step, height - pad - (v / max) * (height - pad * 2)] as const);
  const line = xy.map(([x, y]) => `${x.toFixed(1)},${y.toFixed(1)}`).join(" ");
  const last = xy[n - 1];
  const first = xy[0];
  const area = n > 1 && first && last ? `${first[0].toFixed(1)},${height - 1} ${line} ${last[0].toFixed(1)},${height - 1}` : "";
  return (
    <svg role="img" aria-label={label} width={width} height={height} viewBox={`0 0 ${width} ${height}`} className="text-accent">
      <line x1="0" x2={width} y1={height - 1} y2={height - 1} stroke="var(--border-strong)" strokeOpacity="0.6" />
      {area ? <polygon points={area} fill="currentColor" fillOpacity="0.12" /> : null}
      {n > 1 ? <polyline points={line} fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinejoin="round" strokeLinecap="round" /> : null}
      {last ? <circle cx={last[0]} cy={last[1]} r="2.2" fill="currentColor" /> : null}
    </svg>
  );
}
