import { useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { flushSync } from 'react-dom';
import { ArrowClockwise, ArrowLeft, CalendarBlank, FadersHorizontal, ListBullets, MagnifyingGlass,
  SelectionAll, Shuffle, SquaresFour, GridNine, X, PictureInPicture } from '@phosphor-icons/react';
import type { Ticket } from '../../data';
import Inbox from './Inbox';
import { Timeline, type TimeSlot } from './Timeline';
import { ThemeButton } from '../../app/Cinema';
import Link from '../../app/Link';
import WebDialog from '../../WebDialog';
import { filters, type ToolProps } from './JournalHeader';
import type { TicketOrder } from './collections';

export type TicketLayout = 'compact' | 'large' | 'list';

export function useTicketLayout(account: string) {
  const key = 'keepsite.layout.' + account;
  const [layout, setLayout] = useState<TicketLayout>(() => {
    try {
      const value = localStorage.getItem(key);
      if (value === 'compact' || value === 'list') return value;
    } catch { /* This session can still change layout. */ }
    return 'large';
  });
  return [layout, (value: TicketLayout) => {
    setLayout(value);
    try { localStorage.setItem(key, value); } catch { /* Session only. */ }
  }] as const;
}

const layouts = [
  ['compact', '紧凑', GridNine], ['large', '大图', SquaresFour], ['list', '列表', ListBullets],
] as const;
const orders: [TicketOrder, string][] = [['recent', '最近添加'], ['showtime', '最近观影'], ['oldest', '最早添加']];

interface MobileProps extends Omit<ToolProps, 'count' | 'setListView' | 'listView'> {
  tickets: Ticket[];
  slots: TimeSlot[];
  notice: string;
  onScope: (value: string) => void;
  count: string;
  layout: TicketLayout;
  setLayout: (value: TicketLayout) => void;
  month?: string;
  backgroundControl: ReactNode;
  guestNotice: ReactNode;
  guide: ReactNode;
}

export default function MobileLibrary({ context, tickets, slots, onScope, notice, count, layout, setLayout, month, backgroundControl, guestNotice,
  guide, update, candidates, selecting, toggleSelection, hasResults, busy, retry, refreshing, shuffle }: MobileProps) {
  const [options, setOptions] = useState(false);
  const [searching, setSearching] = useState(!!context.search);
  const [folded, setFolded] = useState(false);
  const marker = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    const element = marker.current;
    if (!element || month) return;
    const measure = () => setFolded(element.getBoundingClientRect().top <= -52);
    measure();
    window.addEventListener('scroll', measure, { passive: true });
    window.addEventListener('resize', measure);
    return () => { window.removeEventListener('scroll', measure); window.removeEventListener('resize', measure); };
  }, [month]);
  const search = useRef<HTMLInputElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const optionsButton = useRef<HTMLButtonElement>(null);
  const active = filters.find(f => f.value === context.filter);
  const searchRange = searching && context.scope && slots.find(s => s.key === context.scope);
  const leaveSearch = () => {
    if (context.search) update({ search: '' });
    setSearching(false);
    requestAnimationFrame(() => trigger.current?.focus({ preventScroll: true }));
  };
  const openSearch = () => {
    // Keep focus inside the tap event, including on mobile browsers that gate the soft keyboard.
    flushSync(() => setSearching(true));
    if (!month) window.scrollTo(0, 0);
    search.current?.focus();
  };
  const jump = (key: string) => {
    onScope(key);
    if (folded) window.scrollTo(0, Math.max(0, (marker.current?.offsetTop ?? 0) + 56));
  };
  useEffect(() => {
    const shortcut = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.isComposing || selecting || document.querySelector('[role="dialog"]')) return;
      if (event.key === 'Escape' && searching) {
        event.preventDefault();
        leaveSearch();
      } else if ((event.key === '/' || (event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k')
          && !(event.target as HTMLElement)?.closest?.('input, textarea, select, [contenteditable]')) {
        event.preventDefault();
        openSearch();
      }
    };
    window.addEventListener('keydown', shortcut);
    return () => window.removeEventListener('keydown', shortcut);
  });
  return <>
    <div ref={marker} className="library-marker" />
    <header className="mobile-library journal-heading" data-folded={folded && !month && !searching} data-searching={searching}>
      <div className="library-row">
        {!searching && !month && <img className="journal-symbol" src="/brand/ticket-k.svg" width="34" height="34" alt="keepsite" />}
        {searching ? <>
          <button className="icon-button" aria-label="退出搜索" onClick={leaveSearch}><ArrowLeft /></button>
          <label className="collection-search">
            <input ref={search} type="search" enterKeyHint="search" aria-label="搜索片名或影院"
              value={context.search} placeholder="片名、影院或拼音" maxLength={200}
              onKeyDown={e => { if (e.key === 'Enter' && !e.nativeEvent.isComposing) e.currentTarget.blur(); }}
              onChange={e => { if (!month) window.scrollTo(0, 0); update({ search: e.target.value }); }} />
          </label>
        </> : <button className="search-prompt" ref={trigger} aria-label="搜索电影票" onClick={openSearch}>
          <MagnifyingGlass size={20} /><span>搜索片名、影院或拼音</span>
        </button>}
        {!searching && <button className="icon-button density-switch"
          aria-label={layout === 'large' ? '切换到紧凑视图' : '切换到大图视图'}
          onClick={() => setLayout(layout === 'large' ? 'compact' : 'large')}>
          <PictureInPicture size={24} weight={layout === 'compact' ? 'fill' : 'regular'} />
        </button>}
        {!searching && !month && <Inbox tickets={tickets} notice={notice} />}
      </div>
      <div className="period-row">
        {searchRange && <button className="cancel-filter search-range" aria-label={'取消范围 · ' + searchRange.label}
          onClick={() => { onScope(''); window.scrollTo(0, 0); }}><span>{searchRange.label}</span><X size={14} /></button>}
        {!searching && !month
          ? <Timeline slots={slots} active={context.scope} collapsed={folded} disabled={selecting} change={jump} />
          : <span role="status" className="collection-count">{count}</span>}
        {active && <button className="cancel-filter" onClick={() => update({ filter: undefined })} aria-label={'取消筛选 · ' + active.label}>{active.label}<X size={14} /></button>}
        <button ref={optionsButton} className="icon-button library-options" aria-label="票夹选项" aria-haspopup="dialog"
          data-active={!!active || context.sort !== 'recent' || undefined} onClick={() => setOptions(true)}><FadersHorizontal size={21} /></button>
      </div>
    </header>
    {!searching && !month && guestNotice}
    {guide}
    <WebDialog title="票夹选项" open={options} onOpenChange={setOptions} returnFocus={optionsButton}>
      <div className="library-sheet">
        <div className="sheet-shortcuts">
          <button disabled={busy || !hasResults} onClick={() => { setOptions(false); toggleSelection(); }}>
            <SelectionAll />{selecting ? '取消选择' : '选择'}
          </button>
          <Link to="/months"><CalendarBlank />观影回顾</Link>
          {!month && <button disabled={!shuffle} onClick={() => { setOptions(false); shuffle?.(); }}><Shuffle />随机回看</button>}
          <button disabled={busy || refreshing} onClick={() => { setOptions(false); retry(); }}><ArrowClockwise />刷新票夹</button>
        </div>
        <h3>布局</h3>
        <div className="layout-options" role="group" aria-label="票夹布局">
          {layouts.map(([key, label, Icon]) => <button key={key} aria-pressed={layout === key}
            aria-label={label + '视图'}
            onClick={() => setLayout(key)}><Icon />{label}</button>)}
        </div>
        <p className="layout-help">大图优先展示星标电影，紧凑视图按三列展示缩略图。</p>
        <label className="sheet-sort">排序
          <select aria-label="电影票排序" value={context.sort} onChange={e => update({ sort: e.target.value as TicketOrder })}>
            {orders.map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select>
        </label>
        <h3>筛选</h3>
        <div className="sheet-filters" role="group" aria-label="筛选电影票">
          <button aria-pressed={!active} onClick={() => update({ filter: undefined })}>全部<small>{candidates.length}</small></button>
          {filters.map(f => <button key={f.value} aria-pressed={active === f} onClick={() => update({ filter: f.value })}>
            {f.label}<small>{candidates.filter(f.matches).length}</small></button>)}
        </div>
        <div className="sheet-footer">
          {backgroundControl}
          <ThemeButton />
          <button className="primary-button" onClick={() => setOptions(false)}>完成</button>
        </div>
      </div>
    </WebDialog>
  </>;
}
