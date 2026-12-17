import { useEffect, useRef, useState, type ReactNode } from 'react';
import { flushSync } from 'react-dom';
import { ArrowClockwise, ArrowLeft, CalendarBlank, FadersHorizontal, ListBullets, MagnifyingGlass,
  SelectionAll, Shuffle, SquaresFour, GridNine, X } from '@phosphor-icons/react';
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
      if (value === 'large' || value === 'list') return value;
    } catch { /* This session can still change layout. */ }
    return 'compact';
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
  count: string;
  layout: TicketLayout;
  setLayout: (value: TicketLayout) => void;
  month?: string;
  backgroundControl: ReactNode;
  guestNotice: ReactNode;
  guide: ReactNode;
  shuffle?: () => void;
}

export default function MobileLibrary({ context, count, layout, setLayout, month, backgroundControl, guestNotice,
  guide, update, candidates, selecting, toggleSelection, hasResults, busy, retry, refreshing, shuffle }: MobileProps) {
  const [options, setOptions] = useState(false);
  const [searching, setSearching] = useState(!!context.search);
  const search = useRef<HTMLInputElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const optionsButton = useRef<HTMLButtonElement>(null);
  const active = filters.find(f => f.value === context.filter);
  const refined = !!active || !!context.search.trim() || !!context.day;
  const leaveSearch = () => {
    if (context.search) update({ search: '' });
    setSearching(false);
    requestAnimationFrame(() => trigger.current?.focus({ preventScroll: true }));
  };
  const openSearch = () => {
    // Keep focus inside the tap event, including on mobile browsers that gate the soft keyboard.
    flushSync(() => setSearching(true));
    search.current?.focus();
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
    <header className="mobile-library journal-heading">
      <div className="library-row">
        {searching ? <>
          <button className="icon-button" aria-label="退出搜索" onClick={leaveSearch}><ArrowLeft /></button>
          <label className="collection-search">
            <input ref={search} type="search" enterKeyHint="search" aria-label="搜索片名或影院"
              value={context.search} placeholder="片名、影院或拼音" maxLength={200}
              onKeyDown={e => { if (e.key === 'Enter' && !e.nativeEvent.isComposing) e.currentTarget.blur(); }}
              onChange={e => update({ search: e.target.value })} />
          </label>
        </> : <>
          <div className="library-name">
            {!month && <img src="/brand/ticket-k.svg" width="28" height="28" alt="" />}
            {month ? <h2>电影</h2> : <h1>电影</h1>}
            {!refined && <span role="status" className="collection-count">{count}</span>}
          </div>
          {!month && <button className="icon-button shuffle" aria-label="随机回看" title="随机回看"
            disabled={!shuffle} onClick={shuffle}><Shuffle /></button>}
          <button ref={trigger} className="icon-button" aria-label="搜索电影票" onClick={openSearch}><MagnifyingGlass /></button>
        </>}
        <button ref={optionsButton} className="icon-button library-options" aria-label="票夹选项" aria-haspopup="dialog"
          data-active={!!active || context.sort !== 'recent' || undefined} onClick={() => setOptions(true)}><FadersHorizontal /></button>
      </div>
      {(refined || searching) && <div className="library-results">
        <span role="status" className="collection-count">{count}</span>
        {active && <button onClick={() => update({ filter: undefined })} aria-label={'取消筛选 · ' + active.label}>{active.label}<X size={14} /></button>}
        {searching && !month && <button className="shuffle" onClick={shuffle} disabled={!shuffle} aria-label="随机回看"><Shuffle size={17} /></button>}
      </div>}
      {!searching && !month && guestNotice}
    </header>
    {guide}
    <WebDialog title="票夹选项" open={options} onOpenChange={setOptions} returnFocus={optionsButton}>
      <div className="library-sheet">
        <div className="sheet-shortcuts">
          <button disabled={busy || !hasResults} onClick={() => { setOptions(false); toggleSelection(); }}>
            <SelectionAll />{selecting ? '取消选择' : '选择'}
          </button>
          <Link to="/months"><CalendarBlank />观影回顾</Link>
          <button disabled={busy || refreshing} onClick={() => { setOptions(false); retry(); }}><ArrowClockwise />刷新票夹</button>
        </div>
        <h3>布局</h3>
        <div className="layout-options" role="group" aria-label="票夹布局">
          {layouts.map(([key, label, Icon]) => <button key={key} aria-pressed={layout === key}
            aria-label={label + '视图'}
            onClick={() => setLayout(key)}><Icon />{label}</button>)}
        </div>
        <p className="layout-help">紧凑视图裁切缩略图，大图保留完整比例。</p>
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
