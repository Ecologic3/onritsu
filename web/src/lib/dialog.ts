import { tick } from 'svelte';

const FOCUSABLE =
  'a[href], button:not(:disabled), input:not(:disabled), select:not(:disabled), textarea:not(:disabled), [tabindex]:not([tabindex="-1"])';

/** Open modals, the one on top last. Only that one gets the keys. */
const stack: Array<{ node: HTMLElement; onClose: () => void }> = [];

interface ModalHandler {
  opened: () => void;
  /** Closed without an element that gets the focus back. */
  closed: () => void;
}

let modalHandler: ModalHandler | null = null;

export function setModalHandler(handler: ModalHandler | null) {
  modalHandler = handler;
}

export function openModals(): number {
  return stack.length;
}

export function closeTopModal() {
  stack.at(-1)?.onClose();
}

/** Keeps focus inside a modal, closes it with Escape and gives focus back afterwards. */
export function dialog(onClose: () => void) {
  return (node: HTMLElement) => attach(node, onClose);
}

function attach(node: HTMLElement, onClose: () => void) {
  const focused = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  // After a mouse click focus would only stay on the button and swallow the shortcuts.
  const opener = focused?.matches(':focus-visible') ? focused : null;
  node.tabIndex = -1;
  if (!node.contains(focused)) {
    (node.querySelector<HTMLElement>('[autofocus]') ?? node).focus({ preventScroll: true });
  }

  const modal = { node, onClose };
  stack.push(modal);
  modalHandler?.opened();

  function handleKeydown(e: KeyboardEvent) {
    if (stack.at(-1) !== modal) return;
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
    stack.splice(stack.indexOf(modal), 1);
    if (!opener?.isConnected) {
      modalHandler?.closed();
      return;
    }
    opener.focus({ preventScroll: true });
    // What is below Now playing takes the focus only after it is closed.
    if (document.activeElement === opener) return;
    void tick().then(() => {
      if (document.activeElement === document.body) opener.focus({ preventScroll: true });
    });
  };
}
