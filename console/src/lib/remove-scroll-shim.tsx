import { createElement, forwardRef, useEffect, type ElementType, type ReactNode } from "react";

// Replacement for `react-remove-scroll` (aliased in vite.config.ts). The real package injects a
// <style> element at runtime, which the control plane's CSP (style-src 'self') blocks. This shim
// renders the same wrapper element and locks background scroll with a class from index.css.
interface Props {
  as?: ElementType;
  enabled?: boolean;
  children?: ReactNode;
  [key: string]: unknown;
}

export const RemoveScroll = forwardRef<HTMLElement, Props>(function RemoveScroll(
  { as: As = "div", enabled = true, children, allowPinchZoom: _a, shards: _s, forwardProps: _f, removeScrollBar: _r, inert: _i, noRelative: _n, noIsolation: _ni, gapMode: _g, ...rest },
  ref,
) {
  useEffect(() => {
    if (!enabled) return;
    document.documentElement.classList.add("sc-scroll-locked");
    return () => document.documentElement.classList.remove("sc-scroll-locked");
  }, [enabled]);
  return createElement(As as ElementType, { ...rest, ref } as Record<string, unknown>, children as ReactNode);
});

export default RemoveScroll;
