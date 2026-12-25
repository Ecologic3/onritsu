/** The element that scrolls `node`, or null when the window does. */
export function scrollParent(node: HTMLElement): HTMLElement | null {
  for (let p = node.parentElement; p && p !== document.body; p = p.parentElement) {
    if (/auto|scroll/.test(getComputedStyle(p).overflowY)) return p;
  }
  return null;
}
