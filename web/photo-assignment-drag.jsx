import React, { useCallback, useEffect, useRef } from 'react';

const DRAG_THRESHOLD = 8;
const SCROLL_EDGE = 64;
const MAX_SCROLL_SPEED = 18;

function scrollStep(y) {
  const height = document.documentElement.clientHeight;
  const edge = Math.min(SCROLL_EDGE, height / 4);
  if (y < edge) return -Math.ceil(MAX_SCROLL_SPEED * (1 - Math.max(0, y) / edge));
  if (y > height - edge) return Math.ceil(MAX_SCROLL_SPEED * Math.min(1, (y - height + edge) / edge));
  return 0;
}

export function PhotoAssignmentDrag({ children, onDrop }) {
  const pending = useRef(null);
  const preview = useRef(null);

  const cancelDrag = useCallback(() => {
    const drag = pending.current;
    if (!drag) return;
    pending.current = null;
    cancelAnimationFrame(drag.frame);
    drag.target?.removeAttribute('data-drop-active');
    if (preview.current) preview.current.hidden = true;
    if (drag.handle.hasPointerCapture(drag.pointerId)) drag.handle.releasePointerCapture(drag.pointerId);
  }, []);

  useEffect(() => {
    function onKeyDown(event) {
      if (event.key === 'Escape') cancelDrag();
    }
    function onVisibilityChange() {
      if (document.hidden) cancelDrag();
    }
    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('blur', cancelDrag);
    document.addEventListener('visibilitychange', onVisibilityChange);
    return () => {
      cancelDrag();
      window.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('blur', cancelDrag);
      document.removeEventListener('visibilitychange', onVisibilityChange);
    };
  }, [cancelDrag]);

  function getTarget(drag, x, y) {
    const group = document.elementFromPoint(x, y)?.closest('[data-photo-group]');
    return group && drag.container.contains(group) && group.dataset.photoGroup !== drag.origin ? group : null;
  }

  function draw(drag) {
    if (pending.current !== drag) return;
    if (!drag.handle.isConnected) {
      cancelDrag();
      return;
    }
    const speed = scrollStep(drag.y);
    if (speed) window.scrollBy({ top: speed, behavior: 'instant' });
    const target = getTarget(drag, drag.x, drag.y);
    if (target !== drag.target) {
      drag.target?.removeAttribute('data-drop-active');
      target?.setAttribute('data-drop-active', '');
      drag.target = target;
    }
    const badge = preview.current;
    const maxLeft = document.documentElement.clientWidth - badge.offsetWidth - 4;
    const left = Math.max(4, Math.min(drag.x + 12, maxLeft));
    const top = Math.max(4, drag.y - badge.offsetHeight - 12);
    badge.style.transform = `translate(${left}px, ${top}px)`;
    drag.frame = requestAnimationFrame(() => draw(drag));
  }

  function start(event, photo, origin) {
    if (pending.current && !pending.current.handle.isConnected) cancelDrag();
    if (pending.current || !event.isPrimary || event.button !== 0) return;
    const handle = event.currentTarget;
    handle.setPointerCapture(event.pointerId);
    pending.current = {
      pointerId: event.pointerId,
      photo,
      origin,
      handle,
      container: handle.closest('.photo-groups'),
      startX: event.clientX,
      startY: event.clientY,
      x: event.clientX,
      y: event.clientY,
      target: null,
      active: false,
    };
  }

  function move(event) {
    const drag = pending.current;
    if (!drag || drag.pointerId !== event.pointerId) return;
    drag.x = event.clientX;
    drag.y = event.clientY;
    if (drag.active || Math.hypot(drag.x - drag.startX, drag.y - drag.startY) < DRAG_THRESHOLD) return;
    drag.active = true;
    preview.current.textContent = drag.photo.name;
    preview.current.hidden = false;
    draw(drag);
  }

  function finish(event) {
    const drag = pending.current;
    if (!drag || drag.pointerId !== event.pointerId) return;
    const target = drag.active ? getTarget(drag, event.clientX, event.clientY) : null;
    cancelDrag();
    if (target) onDrop(drag.photo, target.dataset.photoGroup, drag.origin);
  }

  function cancelPointer(event) {
    if (pending.current?.pointerId === event.pointerId && pending.current.handle === event.target) cancelDrag();
  }

  return <div className="photo-groups" onPointerMove={move} onPointerUp={finish} onPointerCancel={cancelPointer} onLostPointerCapture={cancelPointer}>
    {children(start)}
    <span ref={preview} className="photo-drag-preview" aria-hidden="true" hidden/>
  </div>;
}
