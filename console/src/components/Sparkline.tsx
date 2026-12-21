import { curveMonotoneX } from "@visx/curve";
import { scaleLinear } from "@visx/scale";
import { AreaClosed, LinePath } from "@visx/shape";

/**
 * Lag/throughput sparkline on visx (SVG, no runtime <style>, so it is safe under style-src 'self').
 * Geometry comes from numbers only; no text from the server is injected.
 */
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
  const pts = values.map((v, i) => ({ i, v: v ?? 0 }));
  const n = pts.length;
  const pad = 3;
  const max = Math.max(1, ...pts.map((p) => p.v));
  const x = scaleLinear({ domain: [0, Math.max(1, n - 1)], range: [pad, width - pad] });
  const y = scaleLinear({ domain: [0, max], range: [height - pad, pad] });
  const last = pts[n - 1];
  return (
    <svg role="img" aria-label={label} width={width} height={height} viewBox={`0 0 ${width} ${height}`} className="text-accent">
      <line x1={0} x2={width} y1={height - 1} y2={height - 1} stroke="var(--border-strong)" strokeOpacity={0.6} />
      {n > 1 ? (
        <>
          <AreaClosed data={pts} x={(d) => x(d.i)} y={(d) => y(d.v)} yScale={y} curve={curveMonotoneX} fill="currentColor" fillOpacity={0.12} />
          <LinePath data={pts} x={(d) => x(d.i)} y={(d) => y(d.v)} curve={curveMonotoneX} fill="none" stroke="currentColor" strokeWidth={1.5} strokeLinecap="round" strokeLinejoin="round" />
        </>
      ) : null}
      {last ? <circle cx={x(last.i)} cy={y(last.v)} r={2.2} fill="currentColor" /> : null}
    </svg>
  );
}
