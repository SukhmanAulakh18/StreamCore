// Inline SVG sparkline. All geometry is computed from numbers; no text from the server is injected.
export function Sparkline({
  values,
  label,
  width = 120,
  height = 28,
}: {
  values: (number | null)[];
  label: string;
  width?: number;
  height?: number;
}) {
  const pts = values.map((v) => (v === null ? 0 : v));
  const max = Math.max(1, ...pts);
  const n = pts.length;
  const step = n > 1 ? (width - 2) / (n - 1) : 0;
  const coords = pts.map((v, i) => `${(1 + i * step).toFixed(1)},${(height - 2 - (v / max) * (height - 4)).toFixed(1)}`);
  return (
    <svg role="img" aria-label={label} width={width} height={height} viewBox={`0 0 ${width} ${height}`} className="text-accent">
      <line x1="0" x2={width} y1={height - 1} y2={height - 1} stroke="currentColor" strokeOpacity="0.25" />
      {n > 1 ? <polyline points={coords.join(" ")} fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinejoin="round" /> : null}
    </svg>
  );
}
