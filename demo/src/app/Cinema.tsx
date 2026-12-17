import { useState, type ReactNode } from 'react';
import { CalendarBlank, FilmSlate, GearSix, MoonStars, SignOut, Sun, UserCircle } from '@phosphor-icons/react';
import AddMenu from '../features/tickets/AddMenu';
import Link from './Link';
import type { SignedInSession } from '../api';

type Theme = 'dusk' | 'day';
const key = 'keepsite.appearance';

function readTheme(): Theme {
  try { return localStorage.getItem(key) === 'dusk' ? 'dusk' : 'day'; }
  catch { return 'day'; }
}

document.documentElement.dataset.theme = readTheme();

export function ThemeButton() {
  const [theme, setTheme] = useState(document.documentElement.dataset.theme);
  const night = theme === 'dusk';
  const label = night ? '切换到日场' : '切换到夜场';
  const change = () => {
    const next = night ? 'day' : 'dusk';
    document.documentElement.dataset.theme = next;
    setTheme(next);
    try { localStorage.setItem(key, next); } catch { /* Session-only when storage is unavailable. */ }
  };
  return <button type="button" className="icon-button theme-button" title={label} aria-label={label} onClick={change}>
    {night ? <Sun size={21} /> : <MoonStars size={21} />}
  </button>;
}

export function Brand() {
  return <div className="brand"><span className="visually-hidden">keepsite</span></div>;
}

export function Slogan() {
  return <>Keep the sight, <em>Keep the site.</em></>;
}

interface HeaderProps {
  navigationOnly: boolean;
  addPhoto: (file: File) => void;
  editorReturn?: ReactNode;
  session: SignedInSession;
  logoutBusy: boolean;
  logout: () => void;
  active: 'tickets' | 'new' | 'months' | 'mine' | 'devices';
}

export default function AppHeader({ session, logoutBusy, logout, active, navigationOnly, editorReturn, addPhoto }: HeaderProps) {
  const user = session.user;
  const guest = !!user.guestExpiresAt;
  return <header className="app-header" data-navigation-only={navigationOnly || undefined}>
    {!navigationOnly && <Link to="/tickets" className="desktop-brand"><Brand /></Link>}
    <nav aria-label="主导航" className={editorReturn ? 'editor-return' : undefined}>
      {editorReturn ?? <>
        <Link to="/tickets" current={active === 'tickets'} onNavigate={() => window.scrollTo(0, 0)}><FilmSlate size={21} />票夹</Link>
        <Link to="/months" className="desktop-months" current={active === 'months'}><CalendarBlank size={21} />观影回顾</Link>
        <AddMenu start={addPhoto} />
        <Link to="/mine" current={active === 'mine'}><UserCircle size={21} />我的</Link>
        <Link to="/devices" className="desktop-devices" current={active === 'devices'}><GearSix size={21} />账户与设备</Link>
      </>}
    </nav>
    {!navigationOnly && <div className="account-actions">
      <Link to="/months" className="mobile-months"><CalendarBlank size={21} /><span className="visually-hidden">观影回顾</span></Link>
      <ThemeButton />
      <span className="account-rule" />
      <span className="account-initial" title={guest ? '游客' : user.email}>
        {guest ? <UserCircle size={22} /> : Array.from(user.name.trim() || user.email)[0]?.toUpperCase()}
      </span>
      <span className="account-email" title={user.email}>{guest ? '游客' : user.name.trim() || user.email}</span>
      <button className="icon-button sign-out" aria-label="退出登录" title="退出登录" disabled={logoutBusy} onClick={logout}>
        <SignOut size={20} />
      </button>
    </div>}
  </header>;
}
