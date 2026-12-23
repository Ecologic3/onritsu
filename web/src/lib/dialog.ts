const FOCUSABLE =
  'a[href], button:not(:disabled), input:not(:disabled), select:not(:disabled), textarea:not(:disabled), [tabindex]:not([tabindex="-1"])';

/** Keeps focus inside a modal, closes it with Escape and gives focus back afterwards. */
export function dialog(onClose: () => void) {
  return (node: HTMLElement) => attach(node, onClose);
}

function attach(node: HTMLElement, onClose: () => void) {
  const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  node.tabIndex = -1;
  if (!node.contains(opener)) node.focus({ preventScroll: true });

  function handleKeydown(e: KeyboardEvent) {
    if (e.key === 'Escape') {
      e.preventDefault();
      e.stopPropagation();
      onClose();
      return;
    }
    if (e.key !== 'Tab') return;
    const items = Array.from(node.querySelectorAll<HTMLElement>(FOCUSABLE)).filter(
      (el) => el.getClientRects().length > 0,
    );
    const active = document.activeElement;
    const inside = active !== node && node.contains(active);
    const edge = e.shiftKey ? items[0] : items[items.length - 1];
    if (items.length === 0) {
      e.preventDefault();
    } else if (!inside || active === edge) {
      e.preventDefault();
      (e.shiftKey ? items[items.length - 1] : items[0]).focus();
    }
  }

  document.addEventListener('keydown', handleKeydown, true);
  return () => {
    document.removeEventListener('keydown', handleKeydown, true);
    if (opener?.isConnected) opener.focus({ preventScroll: true });
  };
}
