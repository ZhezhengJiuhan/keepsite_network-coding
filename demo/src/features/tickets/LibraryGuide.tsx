import { useLayoutEffect, useState, type ReactNode } from 'react';
import * as Dialog from '@radix-ui/react-dialog';
import { ArrowRight, Check } from '@phosphor-icons/react';
import type { useCoverPreference } from './coverPreference';
import { useAlbums } from './AlbumCatalog';

const lessons = [
  ['录入电影票', '点 ＋ 选一张原票照片，保存即可。'],
  ['选择封面', '原票会保留，之后可在「账户与设备」更改。'],
  ['找回一场电影', '搜片名、影院或拼音。点开票根就能写备注。'],
  ['整理电影票', '手机长按一张，再长按另一张可连选。电脑点「选择」后可框选。删除前会请你确认。'],
];

export function useLibraryGuide(accountId: string) {
  const key = 'keepsite.guide.v1.' + accountId;
  const [step, setStep] = useState<number | null>(() => {
    try { return localStorage.getItem(key) === 'done' ? null : 0; }
    catch { return 0; }
  });
  const close = () => {
    setStep(null);
    try { localStorage.setItem(key, 'done'); }
    catch { /* Private browsing can limit this preference to the open session. */ }
  };
  return { step, setStep, close };
}

type CoverSetting = ReturnType<typeof useCoverPreference>;

function CoverExamples({ setting }: { setting: CoverSetting }) {
  return <div>
    <fieldset className="guide-covers" disabled={setting.saving || !setting.preference}>
      <legend className="visually-hidden">选择票夹封面</legend>
      {(['poster', 'original'] as const).map(value => <label key={value}>
        <img src={value === 'poster' ? '/guide/1.png' : '/guide/3.png'} alt="" />
        <input type="radio" name="guide-cover" checked={setting.preference === value}
          onChange={() => void setting.save(value)} />
        {value === 'poster' ? '电影海报' : '原票照片'}
      </label>)}
    </fieldset>
    {setting.saving && <small role="status">正在保存偏好…</small>}
    {(setting.error || setting.retryValue) && <div role="alert" className="form-error">{setting.error || '封面设置尚未保存'}
      <button className="text-button" onClick={() => void (setting.retryValue
        ? setting.save(setting.retryValue) : setting.refresh())}>重试设置</button>
    </div>}
  </div>;
}

function Illustration({ step }: { step: number }) {
  const images = step === 0 ? [1, 2] : step === 2 ? [4] : [5, 6];
  return <div className="guide-example">
    <div className="guide-photos" aria-hidden="true">
      {images.map(image => <img key={image} src={'/guide/' + image + '.png'} alt="" />)}
    </div>
    {step === 2 && <span className="example-caption">“夏夜的露天电影。”</span>}
  </div>;
}

function Spotlight({ step, children, close, stars }: { step: number; children: ReactNode; close: () => void; stars: boolean }) {
  const [target, setTarget] = useState<DOMRect>();
  useLayoutEffect(() => {
    window.scrollTo({ top: 0, behavior: 'instant' });
    const find = () => {
      const selector = ['.mobile-upload', '.library-options', '.search-prompt', stars ? '.ticket-card .star-action' : '.library-options'][step];
      const node = document.querySelector<HTMLElement>(selector) ?? document.querySelector<HTMLElement>('.library-options');
      const rect = node?.getBoundingClientRect();
      setTarget(rect?.width && rect.height ? rect : undefined);
    };
    const observer = new ResizeObserver(find);
    const shell = document.querySelector('.keepsite-shell');
    if (shell) observer.observe(shell);
    window.addEventListener('resize', find);
    find();
    return () => { observer.disconnect(); window.removeEventListener('resize', find); };
  }, [step, stars]);
  const above = step === 0 && target;
  return <Dialog.Root open onOpenChange={open => { if (!open) close(); }}>
    <Dialog.Portal>
      <Dialog.Overlay className="tour-overlay">
        {target && <div className="tour-focus" style={{
          left: target.left - 4, top: target.top - 4, width: target.width + 8,
          height: step === 3 ? Math.min(78, target.height + 8) : target.height + 8,
        }} />}
      </Dialog.Overlay>
      <Dialog.Content className="tour-panel" aria-describedby={undefined} onPointerDownOutside={e => e.preventDefault()}
        onOpenAutoFocus={e => { e.preventDefault(); (e.target as HTMLElement).focus(); }}
        style={above ? { bottom: innerHeight - target.top + 22 } : { top: Math.min(innerHeight * 0.36,
          (target?.top ?? 20) + (step === 3 ? 78 : target?.height ?? 44) + 22) }}>
        <Dialog.Title className="visually-hidden">欢迎使用票夹</Dialog.Title>
        {children}
      </Dialog.Content>
    </Dialog.Portal>
  </Dialog.Root>;
}

export default function LibraryGuide({ guide, setting, guest, mobile, hasTickets }: {
  hasTickets: boolean;
  guide: ReturnType<typeof useLibraryGuide>; setting: CoverSetting; guest: boolean; mobile: boolean;
}) {
  const { step, setStep, close } = guide;
  const { enabled, catalog } = useAlbums();
  if (step === null) return null;
  const last = step === lessons.length - 1;
  const content = <section className="library-guide" data-step={step} aria-label="新手教学">
    {step !== 1 && <Illustration step={step} key={step} />}
    <div className="guide-copy">
      <div className="guide-meta"><span>新手教学 · {step + 1} / {lessons.length}</span></div>
      <div aria-live="polite" aria-atomic="true">
        <h2>{lessons[step][0]}</h2>
        <p>{step === 0 && guest && '新游客自带 6 张示例票。'}{mobile ? [
          enabled ? '点底部的 ＋，从相册选票或拍照，也可以创建收藏夹。' : '点底部的 ＋，从相册选票或拍照录入。',
          '选一种喜欢的封面。原票始终保留，之后也能在账户设置里更改。',
          '搜片名、影院或拼音。点年份或月份筛选，也能左右滑动票墙切换时间。点「电影」查看全部。',
          enabled && catalog && hasTickets ? '点星标让电影出现在首页。长按票根可多选、加入收藏夹或删除，删除前会请你确认。'
            : '点筛选图标可切换布局、排序或进入多选。长按票根也能多选，删除前会请你确认。',
        ][step] : lessons[step][1]}</p>
      </div>
      {step === 1 && <CoverExamples setting={setting} />}
    </div>
    <div className="guide-actions">
      <button className="guide-skip" onClick={close}>跳过教学</button>
      {step > 0 && <button className="text-button" disabled={step === 1 && setting.saving}
        onClick={() => setStep(step - 1)}>上一步</button>}
      <button className="primary-button" disabled={step === 1 && setting.saving} onClick={() => last ? close() : setStep(step + 1)}>
        {last ? '完成教学' : '下一步'}{last ? <Check size={16} /> : <ArrowRight size={16} />}
      </button>
    </div>
  </section>;
  return mobile ? <Spotlight step={step} close={close} stars={enabled && !!catalog && hasTickets}>{content}</Spotlight> : content;
}
