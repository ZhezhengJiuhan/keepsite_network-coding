import { useEffect, useRef, useState } from 'react';
import type { Ticket } from '../../data';
import { ticketMonth } from './collections';

export interface TimeSlot { key: string; label: string; count: number }

export function timeline(tickets: Ticket[], active?: string): TimeSlot[] {
  const dates = tickets.map(t => ticketMonth(t.fields.showtime, t.createdAt)).filter((d): d is string => !!d);
  const sparse = new Set(dates.map(d => d.slice(0, 4))).size > 1 && dates.length < 24;
  const groups = new Map<string, number>();
  for (const day of dates) {
    const key = sparse ? day.slice(0, 4) : day;
    groups.set(key, 1 + (groups.get(key) ?? 0));
  }
  // An active range can outlive a change in the collection's density.
  if (active && /^\d{4}/.test(active) && !groups.has(active)) groups.set(active, dates.filter(d => d.startsWith(active)).length);
  const slots = [...groups].sort(([a], [b]) => b.localeCompare(a)).map(([key, count]) =>
    ({ key, label: key.slice(0, 4) + '年' + (key.length === 7 ? Number(key.slice(5)) + '月' : ''), count }));
  return [{ key: '', label: '电影', count: tickets.length }, ...slots];
}

/** Direct manipulation on the dial or on the wall. Keep vertical pan, pinch and the system back edge free. */
export function Timeline({ slots, active, collapsed, disabled, change }: {
  slots: TimeSlot[]; active?: string; collapsed: boolean; disabled: boolean; change: (key: string) => void;
}) {
  const root = useRef<HTMLDivElement>(null);
  const [drag, setDrag] = useState(0);
  const [snap, setSnap] = useState(false);
  const index = Math.max(0, slots.findIndex(s => s.key === (active ?? '')));
  const current = slots[index];
  const latest = useRef({ change, slots, index });
  latest.current = { change, slots, index };
  const moved = useRef(false);
  useEffect(() => {
    const target = root.current?.querySelector<HTMLElement>('[aria-current]');
    const tabs = target?.parentElement;
    if (!collapsed && tabs && target) tabs.scrollLeft = target.offsetLeft - (tabs.clientWidth - target.offsetWidth) / 2;
  }, [active, collapsed]);
  useEffect(() => {
    const node = root.current;
    if (!node || disabled) return;
    const main = node.closest('main')!;
    let start: { id: number; x: number; y: number; target: HTMLElement; offset: number } | undefined;
    let timer = 0;
    const reset = () => { start = undefined; setDrag(0); setSnap(false); };
    const down = (e: PointerEvent) => {
      moved.current = false;
      if (!e.isPrimary) { reset(); return; }
      const el = e.target as HTMLElement;
      if (e.button || e.clientX < 24 || e.clientX > window.innerWidth - 24 ||
          el.closest('.feature-card, .star-action, .quick-delete, input, .library-options') ||
          !(el.closest('.grid-interaction') || collapsed && node.contains(el))) return;
      start = { id: e.pointerId, x: e.clientX, y: e.clientY, target: el, offset: 0 };
    };
    const move = (e: PointerEvent) => {
      if (!start || start.id !== e.pointerId) return;
      const dx = e.clientX - start.x, dy = e.clientY - start.y;
      if (!moved.current) {
        if (Math.hypot(dx, dy) < 10) return;
        if (Math.abs(dx) < 1.4 * Math.abs(dy)) { reset(); return; }
        moved.current = true;
        clearTimeout(timer);
        setSnap(false);
        if (start.target.isConnected) start.target.setPointerCapture(e.pointerId);
      }
      const { index, slots } = latest.current;
      const atEdge = dx > 0 && !index || dx < 0 && index === slots.length - 1;
      start.offset = Math.max(-1, Math.min(1, dx / 92)) * (atEdge ? 0.22 : 1);
      setDrag(start.offset);
    };
    const end = (e: PointerEvent) => {
      if (!start || e.pointerId !== start.id) return;
      const { slots, index, change } = latest.current;
      const offset = start.offset;
      start = undefined;
      if (!moved.current) return;
      const destination = slots[index - Math.sign(offset)];
      if (Math.abs(offset) >= 0.43 && destination) change(destination.key);
      setSnap(true);
      setDrag(0);
      timer = window.setTimeout(() => setSnap(false), 180);
    };
    const click = (e: MouseEvent) => {
      if (!moved.current || !e.detail) return;
      moved.current = false;
      e.preventDefault();
      e.stopPropagation();
    };
    main.addEventListener('pointerdown', down);
    main.addEventListener('pointermove', move);
    main.addEventListener('pointerup', end);
    main.addEventListener('pointercancel', reset);
    main.addEventListener('click', click, true);
    window.addEventListener('blur', reset);
    return () => {
      clearTimeout(timer);
      main.removeEventListener('pointerdown', down);
      main.removeEventListener('pointermove', move);
      main.removeEventListener('pointerup', end);
      main.removeEventListener('pointercancel', reset);
      main.removeEventListener('click', click, true);
      window.removeEventListener('blur', reset);
      setDrag(0);
      setSnap(false);
    };
  }, [collapsed, disabled]);
  const rolling = drag !== 0 || snap;
  return <div className="time-rail" ref={root} role="group" aria-label="切换观影时间" data-folded={collapsed} data-rolling={rolling}
    onKeyDown={e => {
      if (e.key !== 'ArrowLeft' && e.key !== 'ArrowRight') return;
      e.preventDefault();
      const step = e.key === 'ArrowRight' ? 1 : -1;
      if (slots[index + step]) change(slots[index + step].key);
    }}>
    <div className="time-tabs">
      {slots.map((slot, i) => <button type="button" key={slot.key} onClick={() => change(slot.key)}
        aria-current={i === index ? 'true' : undefined} disabled={disabled}>
        {i ? slot.label : <span role="heading" aria-level={1}>电影</span>}
        {i === index && <small>{slot.count} 张</small>}
      </button>)}
    </div>
    {collapsed && <button className="time-current" disabled={disabled} aria-label={current.label + ' · ' + current.count + ' 张，选择时间'}
      onClick={() => index ? change('') : window.scrollTo(0, 0)}>
      <b>{current.label}</b><span>{current.count} 张</span>
    </button>}
    {rolling && <div className="time-wheel" aria-hidden="true" data-snap={snap}>
      {slots.slice(Math.max(0, index - 2), index + 3).map(slot => {
        const relative = slots.indexOf(slot) - index + drag;
        return <span key={slot.key} style={{
          transform: 'rotateY(' + relative * 56 + 'deg) translateZ(102px)',
          opacity: Math.max(0, 1 - Math.abs(relative) * 0.66),
        }}>{slot.label}</span>;
      })}
    </div>}
  </div>;
}
