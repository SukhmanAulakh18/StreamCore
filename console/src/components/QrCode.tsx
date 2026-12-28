import qrcode from "qrcode-generator";

/** Modules of quiet zone around the code; scanners need four. */
const MARGIN = 4;

/**
 * `text` as a QR code, drawn here as SVG elements (no inline styles, images or markup strings, so the strict CSP holds).
 * Always black on white, whatever the theme: many cameras cannot read an inverted code.
 */
export function QrCode({ text, label }: { text: string; label: string }) {
  const qr = qrcode(0, "M");
  qr.addData(text);
  qr.make();
  const count = qr.getModuleCount();
  let path = "";
  for (let row = 0; row < count; row++) {
    for (let col = 0; col < count; col++) {
      if (qr.isDark(row, col)) path += `M${col + MARGIN} ${row + MARGIN}h1v1h-1z`;
    }
  }
  const size = count + MARGIN * 2;
  return (
    <svg role="img" aria-label={label} viewBox={`0 0 ${size} ${size}`} width={192} height={192} shapeRendering="crispEdges">
      <rect width={size} height={size} fill="#fff" />
      <path d={path} fill="#000" />
    </svg>
  );
}
