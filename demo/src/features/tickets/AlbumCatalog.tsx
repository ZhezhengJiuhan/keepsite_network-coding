import { createContext, useContext, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { Check, FolderPlus, PencilSimple, Plus, Star, Trash } from '@phosphor-icons/react';
import { errorMessage, getCatalog, saveCatalog, type AccountCatalog, type Album, type Catalog } from '../../api';
import type { Ticket } from '../../data';
import WebDialog from '../../WebDialog';
import Link from '../../app/Link';

type Panel = { kind: 'pick' | 'create'; ids: string[]; versions: Map<string, number>; version: string }
  | { kind: 'manage' } | { kind: 'rename' | 'remove'; album: Album; version: string };

function catalogContent(value: Catalog) {
  return JSON.stringify([value.starred, value.albums.map(a => [a.id, a.name, a.ticketIds])]);
}

export function useCatalog(owner: string, enabled: boolean, tickets: Ticket[], path: string) {
  const [snapshot, setSnapshot] = useState<AccountCatalog>();
  const [panel, setPanel] = useState<Panel>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const latest = useRef<AccountCatalog | undefined>(undefined);
  const lock = useRef(false);
  const inFlight = useRef<AbortController | undefined>(undefined);
  const epoch = useRef(0);
  const previousIds = useRef<Set<string>>(new Set());
  const removed = useRef(false);
  useLayoutEffect(() => {
    setPanel(undefined);
    setError('');
  }, [path]);
  const accept = (value: AccountCatalog) => {
    const before = latest.current;
    if (before?.version === value.version && catalogContent(before.catalog) !== catalogContent(value.catalog)) {
      throw new Error('收藏版本异常，请刷新后再试。');
    }
    latest.current = value;
    setSnapshot(value);
    setError('');
  };
  const refresh = async () => {
    if (!enabled || lock.current || inFlight.current || document.visibilityState === 'hidden') return;
    const request = new AbortController();
    inFlight.current = request;
    try {
      const data = await getCatalog(owner, latest.current?.version, request.signal);
      if (data && !request.signal.aborted) accept(data);
    } catch (failure) {
      if (!request.signal.aborted && !latest.current) setError(errorMessage(failure));
    } finally {
      if (inFlight.current === request) inFlight.current = undefined;
    }
  };
  useEffect(() => {
    if (!enabled) {
      latest.current = undefined;
      setSnapshot(undefined);
      setBusy(false);
      lock.current = false;
      return;
    }
    const wake = () => void refresh();
    wake();
    const timer = window.setInterval(wake, 15_000);
    window.addEventListener('focus', wake);
    window.addEventListener('online', wake);
    document.addEventListener('visibilitychange', wake);
    return () => {
      ++epoch.current;
      inFlight.current?.abort();
      inFlight.current = undefined;
      clearInterval(timer);
      window.removeEventListener('focus', wake);
      window.removeEventListener('online', wake);
      document.removeEventListener('visibilitychange', wake);
    };
  }, [owner, enabled]);
  useEffect(() => {
    const currentIds = new Set(tickets.filter(ticket => ticket.deletedAt === null).map(ticket => ticket.id));
    if ([...previousIds.current].some(id => !currentIds.has(id))) removed.current = true;
    previousIds.current = currentIds;
    if (!enabled || !removed.current || busy || lock.current) return;
    removed.current = false;
    // A deletion commits its catalog change in the same server transaction. Reject in-flight old reads.
    inFlight.current?.abort();
    inFlight.current = undefined;
    latest.current = undefined;
    setSnapshot(undefined);
    void refresh();
  }, [tickets, enabled, busy]);
  useEffect(() => {
    if (!message) return;
    const timer = window.setTimeout(() => setMessage(''), 2400);
    return () => clearTimeout(timer);
  }, [message]);
  const change = async (next: Catalog, feedback: string, version = snapshot?.version) => {
    if (!enabled || !snapshot || lock.current) return false;
    if (version !== latest.current?.version || snapshot !== latest.current) {
      setError('收藏已更新，请重新核对。');
      return false;
    }
    const generation = ++epoch.current;
    inFlight.current?.abort();
    inFlight.current = undefined;
    lock.current = true;
    setBusy(true);
    setError('');
    try {
      const saved = await saveCatalog({ ...snapshot, catalog: next });
      if (epoch.current !== generation) return false;
      if (catalogContent(saved.catalog) !== catalogContent(next)) {
        throw new Error('收藏保存结果需要核对。');
      }
      accept(saved);
      setMessage(feedback);
      return true;
    } catch (failure) {
      if (epoch.current !== generation) return false;
      // A dropped reply need not mean a dropped write. Read the server before another edit.
      const request = new AbortController();
      inFlight.current = request;
      try {
        const current = await getCatalog(owner, undefined, request.signal);
        if (current && generation === epoch.current) {
          accept(current);
          if (catalogContent(current.catalog) === catalogContent(next)) {
            setMessage(feedback);
            return true;
          }
        }
      } catch {
        if (epoch.current === generation) { latest.current = undefined; setSnapshot(undefined); }
      } finally { if (inFlight.current === request) inFlight.current = undefined; }
      if (generation === epoch.current) setError(errorMessage(failure));
      return false;
    } finally {
      if (generation === epoch.current) { lock.current = false; setBusy(false); }
    }
  };
  const catalog = snapshot?.catalog;
  const openAlbum = (kind: 'pick' | 'create', ids: string[]) => {
    if (!snapshot || lock.current) return;
    const selected = new Set(ids);
    const versions = new Map(tickets.filter(t => selected.has(t.id) && t.deletedAt === null).map(t => [t.id, t.version]));
    setPanel({ kind, ids, versions, version: snapshot.version });
  };
  let staleTickets = false;
  if (panel && 'ids' in panel && panel.ids.length) {
    const versions = new Map(tickets.filter(t => t.deletedAt === null).map(t => [t.id, t.version]));
    staleTickets = panel.ids.some(id => !versions.has(id) || panel.versions.get(id) !== versions.get(id));
  }
  const toggleStar = (id: string) => {
    if (!catalog) return;
    const was = catalog.starred.includes(id);
    const starred = was ? catalog.starred.filter(key => key !== id) : [id, ...catalog.starred];
    void change({ ...catalog, starred }, was ? '已取消星标' : '已加入星标收藏');
  };
  return { catalog, version: snapshot?.version, enabled, busy, message, panel, setPanel, error, setError, refresh, change, toggleStar, openAlbum, staleTickets };
}

type State = ReturnType<typeof useCatalog>;
const CatalogContext = createContext<State | null>(null);
export const useAlbums = () => useContext(CatalogContext)!;

export function CatalogProvider({ state, children }: { state: State; children: ReactNode }) {
  const { busy, error, setError, refresh, message, panel, setPanel } = state;
  return <CatalogContext.Provider value={state}>
    {children}
    {message && !panel && <p role="status" className="brief-feedback">{message}</p>}
    {error && !panel && <div role="alert" className="catalog-alert">{error}
      <button onClick={() => { setError(''); void refresh(); }}>刷新收藏</button>
    </div>}
    {panel && <WebDialog open title={panel.kind === 'pick' ? '加入收藏夹' : panel.kind === 'manage' ? '管理收藏夹'
      : panel.kind === 'remove' ? '删除收藏夹？' : panel.kind === 'rename' ? '重命名收藏夹' : '创建收藏夹'}
      onOpenChange={open => { if (!open && !busy) { setPanel(undefined); setError(''); } }}>
      <AlbumPanel key={panel.kind} panel={panel} />
    </WebDialog>}
  </CatalogContext.Provider>;
}

function AlbumPanel({ panel }: { panel: Panel }) {
  const { catalog, version, error, setError, change, busy, enabled, setPanel, openAlbum, staleTickets, refresh } = useAlbums();
  const [name, setName] = useState(panel.kind === 'rename' ? panel.album.name : '');
  if (!enabled) return <p>当前服务还未开放收藏同步，请稍后再试。</p>;
  if (!catalog || !version) return <p>{error || '正在读取收藏…'} <button className="text-button" onClick={refresh}>刷新收藏</button></p>;
  const close = () => { setPanel(undefined); setError(''); };
  const switchTo = (next: Panel) => { setPanel(next); setError(''); };
  if (staleTickets || 'ids' in panel && panel.version !== version) return <>
    <p role="alert">电影票或收藏夹已更新，请重新选择。</p>
    <button className="text-button" onClick={close}>返回核对</button>
  </>;
  if ('version' in panel && panel.version !== version) return <>
    <p role="alert">收藏夹已在其他设备更新。请重新核对后操作。</p>
    <button className="text-button" onClick={() => switchTo({ kind: 'manage' })}>返回管理收藏夹</button>
  </>;
  const save = async (albums: Album[], result: string, expected = version) => {
    if (await change({ ...catalog, albums }, result, expected)) close();
  };
  const currentAlbums = catalog.albums;
  const submit = () => {
    const clean = name.trim();
    if (!clean || [...clean].length > 40) { setError('请输入 1 至 40 个字的名称。'); return; }
    if (currentAlbums.some(a => a.name.toLowerCase() === clean.toLowerCase() && (panel.kind !== 'rename' || a.id !== panel.album.id))) {
      setError('已有同名收藏夹。'); return;
    }
    if (panel.kind === 'rename') void save(currentAlbums.map(a => a.id === panel.album.id ? { ...a, name: clean } : a), '名称已更新', panel.version);
    if (panel.kind === 'create') void save([{ id: crypto.randomUUID(), name: clean, ticketIds: panel.ids }, ...currentAlbums], '已创建「' + clean + '」');
  };
  return <div className="album-panel">
    {panel.kind === 'pick' && <>
      <p>一张电影票可以加入多个收藏夹。</p>
      {currentAlbums.map(a => {
        const all = panel.ids.every(id => a.ticketIds.includes(id));
        return <button type="button" key={a.id} disabled={busy} className="album-option" aria-pressed={all}
          onClick={() => {
            const ids = all ? a.ticketIds.filter(id => !panel.ids.includes(id)) : [...new Set([...panel.ids, ...a.ticketIds])];
            void save(currentAlbums.map(item => item.id === a.id ? { ...a, ticketIds: ids } : item), all ? '已从收藏夹移出，原票保留' : '已加入「' + a.name + '」');
          }}>
          <span>{a.name}</span><small>{all ? '移出' : a.ticketIds.length + ' 张'}</small>{all && <Check />}
        </button>;
      })}
    </>}
    {panel.kind === 'manage' && currentAlbums.map(album => <div key={album.id} className="album-option">
      <span>{album.name}</span><small>{album.ticketIds.length} 张</small>
      <button className="icon-button" aria-label={'重命名' + album.name} onClick={() => switchTo({ kind: 'rename', album, version })}><PencilSimple /></button>
      <button className="icon-button" aria-label={'删除收藏夹' + album.name} onClick={() => switchTo({ kind: 'remove', album, version })}><Trash /></button>
    </div>)}
    {(panel.kind === 'pick' || panel.kind === 'manage') && <button className="secondary-button wide" disabled={busy}
      onClick={() => openAlbum('create', panel.kind === 'pick' ? panel.ids : [])}><Plus />创建收藏夹</button>}
    {panel.kind === 'remove' && <>
      <p>删除「{panel.album.name}」后，电影票和星标都会保留。</p>
      <button type="button" className="danger-button wide" disabled={busy}
        onClick={() => void save(currentAlbums.filter(a => a.id !== panel.album.id), '收藏夹已删除，电影票已保留', panel.version)}>确认删除收藏夹</button>
    </>}
    {(panel.kind === 'create' || panel.kind === 'rename') && <form onSubmit={e => { e.preventDefault(); submit(); }}>
      <label>收藏夹名称<input type="text" autoFocus placeholder="例如，和家人看的电影" value={name}
        onChange={e => setName(e.target.value)} /></label>
      <button className="primary-button wide" disabled={busy || !name.trim()}>{panel.kind === 'create' ? '创建' : '保存名称'}</button>
    </form>}
    {error && <p className="form-error" role="alert">{error}</p>}
  </div>;
}

export function StarButton({ ticket }: { ticket: Ticket }) {
  const { catalog, busy, toggleStar, enabled } = useAlbums();
  if (!enabled) return null;
  const active = catalog?.starred.includes(ticket.id);
  return <button type="button" disabled={!catalog || busy} aria-pressed={!!active}
    aria-label={(active ? '取消星标' : '星标收藏') + '《' + (ticket.fields.title || '电影票') + '》'}
    className="star-action icon-button" onClick={() => toggleStar(ticket.id)}>
    <Star size={21} weight={active ? 'fill' : 'regular'} />
  </button>;
}

export function AddToAlbum({ ids }: { ids: string[] }) {
  const { openAlbum, catalog, busy, enabled } = useAlbums();
  if (!enabled) return null;
  return <button type="button" className="text-button add-album" disabled={!catalog || busy || !ids.length}
    aria-label="加入收藏夹" onClick={() => openAlbum('pick', ids)}><FolderPlus size={20} /><span>收藏夹</span></button>;
}

export function AlbumShelf({ tickets }: { tickets: Ticket[] }) {
  const { catalog, enabled, setPanel, openAlbum, busy } = useAlbums();
  if (!enabled || !catalog) return null;
  const ids = new Set(tickets.map(t => t.id));
  return <section className="mine-section my-albums">
    <div className="album-caption"><h2>收藏</h2><button className="text-button" onClick={() => setPanel({ kind: 'manage' })}>管理收藏夹</button></div>
    <div className="album-strip">
      <Link to="/tickets?scope=stars"><Star weight="fill" /><b>星标收藏</b><small>{catalog.starred.filter(id => ids.has(id)).length} 张</small></Link>
      {catalog.albums.map(a => <Link key={a.id} to={'/tickets?scope=album-' + a.id}>
        <FolderPlus /><b>{a.name}</b><small>{a.ticketIds.filter(id => ids.has(id)).length} 张</small>
      </Link>)}
      <button disabled={busy} onClick={() => openAlbum('create', [])}><Plus />创建收藏夹</button>
    </div>
  </section>;
}
