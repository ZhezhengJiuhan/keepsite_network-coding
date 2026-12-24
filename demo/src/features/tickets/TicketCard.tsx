import { useEffect, useRef } from 'react';
import { CaretLeft, CaretRight, Check, NotePencil, Trash } from '@phosphor-icons/react';
import type { Ticket } from '../../data';
import Link from '../../app/Link';
import TicketImage from './TicketImage';
import { useTicketCover } from './coverPreference';
import { processingLabels } from './processing';
import { StarButton } from './AlbumCatalog';
import { posterArt } from './Backdrop';

interface TicketCardProps {
  ticket: Ticket;
  to: string;
  onOpen?: () => void;
  fresh?: boolean;
  searching?: boolean;
  listView: boolean;
  selected?: boolean;
  onToggle: (id: string, range: boolean) => void;
  onDelete: (ticket: Ticket) => void;
  busy: boolean;
  feature?: { slide: number; total: number; turn: (direction: number) => void };
}

export default function TicketCard({ ticket, to, onOpen, fresh, searching, listView, selected, onToggle, onDelete, busy, feature }: TicketCardProps) {
  const swipe = useRef<{ x: number; y: number } | null>(null);
  const card = useRef<HTMLElement>(null);
  const carousel = !!feature && feature.total > 1 && selected === undefined;
  useEffect(() => {
    const node = card.current;
    if (!node || !carousel) return;
    // Claim only horizontal swipes. Let the browser handle vertical scrolling and pinch.
    const move = (event: TouchEvent) => {
      const start = swipe.current;
      if (!start || !event.cancelable || event.touches.length !== 1) return;
      const point = event.touches[0], dx = Math.abs(point.clientX - start.x);
      if (dx > 8 && dx > Math.abs(point.clientY - start.y) * 1.4) event.preventDefault();
    };
    node.addEventListener('touchmove', move, { passive: false });
    return () => node.removeEventListener('touchmove', move);
  }, [carousel]);
  const cover = useTicketCover(ticket);
  const { title, cinema, showtime, hall, seat } = ticket.fields;
  const { original, poster } = ticket.media;
  const { status } = ticket.processing;
  const name = title || '待补充片名';
  return <article ref={card} className={feature ? 'ticket-card feature-card' : 'ticket-card'} data-ticket={ticket.id} data-fresh={fresh || undefined}
    data-artwork={feature && cover && cover === posterArt(ticket) || undefined}
    onPointerDown={e => { swipe.current = carousel && e.isPrimary &&
      !(e.target as HTMLElement).closest('button') ? { x: e.clientX, y: e.clientY } : null; }}
    onPointerCancel={() => { swipe.current = null; }}
    onPointerUp={e => {
      const start = swipe.current;
      swipe.current = null;
      if (!feature || !start || selected !== undefined) return;
      const delta = e.clientX - start.x;
      if (Math.abs(delta) > 40 && Math.abs(delta) > Math.abs(e.clientY - start.y) * 1.4) feature.turn(delta < 0 ? 1 : -1);
    }}
    data-searching={searching || undefined} data-selected={selected}>
    <Link to={to} onNavigate={onOpen} inert={selected !== undefined}>
      <TicketImage retry={false} media={cover} fallback={cover === poster ? original : undefined} title={title} />
      <div className="ticket-card-copy">
        {feature && <span className="feature-label">{feature.total ? '星标收藏' : '最近添加'}</span>}
        <h2>{name}</h2>
        {ticket.note && <span className="has-note" title="已写备注"><NotePencil size={16} /><span className="visually-hidden">有备注</span></span>}
        <p className="ticket-cinema">{cinema || '影院未填写'}</p>
        <p className="ticket-date">{showtime
          ? <time dateTime={showtime}>{showtime.slice(0, 10).replace(/-/g, '.')}{listView && '  ' + showtime.slice(11, 16)}</time>
          : '日期待补充 · 按录入月份归档'}</p>
        {listView && (hall || seat) && <p className="ticket-seat">{[hall, seat].filter(Boolean).join(' · ')}</p>}
        {!['not_started', 'ready'].includes(status) && <span className="status-pill" data-state={status}>
          <span>{processingLabels[status]}</span>
          {status === 'no_match' && <span className="original-badge" aria-hidden="true">原票</span>}
        </span>}
        {original.cloudStatus !== 'saved' && <p className="ticket-cloud-warning">原票尚未云存</p>}
        {poster && poster.cloudStatus !== 'saved' && <p className="ticket-cloud-warning">海报尚未云存</p>}
      </div>
      {listView && <CaretRight size={18} aria-hidden="true" />}
    </Link>
    {feature && feature.total > 1 && selected === undefined && <div className="feature-switch">
      <button type="button" className="feature-step" aria-label="上一张收藏" onClick={() => feature.turn(-1)}><CaretLeft /></button>
      <span>{feature.slide + 1} / {feature.total}</span>
      <button type="button" className="feature-step" aria-label="下一张收藏" onClick={() => feature.turn(1)}><CaretRight /></button>
    </div>}
    {selected === undefined && <StarButton ticket={ticket} />}
    {/* Never animate a small dark trash button into a full-card selection overlay. */}
    {selected === undefined ? (
      <button key="delete" type="button" className="quick-delete" disabled={busy} aria-label={'快速删除《' + name + '》'}
        title="快速删除" onClick={() => onDelete(ticket)}><Trash size={18} /></button>
    ) : (
      <button key="select" type="button" className="select-ticket" aria-pressed={selected} disabled={busy}
        aria-label={'选择《' + name + '》' + (showtime ? ' ' + showtime.replace('T', ' ') : '')}
        onClick={event => onToggle(ticket.id, event.shiftKey)}>
        <span>{selected && <Check size={17} weight="bold" />}</span>
      </button>
    )}
  </article>;
}
