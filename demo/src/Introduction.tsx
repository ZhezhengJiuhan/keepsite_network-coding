import { useEffect, useState } from 'react';
import { ArrowRight, CalendarBlank, EnvelopeSimple, FilmSlate, GithubLogo, MoonStars, NotePencil, Sun } from '@phosphor-icons/react';
import { Brand, Slogan } from './app/Cinema';
import './introduction.css';

const features = [
  {
    title: '收藏票根', Icon: FilmSlate, heading: '原票和海报，都留着。',
    copy: '拍下电影票，保存放映时间、影院和座位。找到匹配的海报后，你可以选它做封面，也能随时翻回原票。',
  },
  {
    title: '写下感受', Icon: NotePencil, heading: '记下当时不想忘的事。',
    copy: '在电影票旁留一段短短的备注。下次打开「我的」，写过的观影随笔就放在一起。',
  },
  {
    title: '按月回看', Icon: CalendarBlank, heading: '从一个月份，回到那一天。',
    copy: '翻开月份相册，在日历上找到那一场电影。也可以随手点一次随机回看，看看今天会遇到哪张票。',
  },
];

function PublicBrand() {
  return <div className="intro-brand">
    <img src="/brand/ticket-k.svg" alt="" width="40" height="40" />
    <Brand />
  </div>;
}

// Reserve the print's space before decoding. These are small public previews, independent
// of the original PNGs used to create and verify the six guest tickets.
function Print({ id, alt = '' }: { id: 1 | 2 | 3 | 4 | 5; alt?: string }) {
  const heights = [506, 506, 168, 288, 250];
  return <img src={'/cinema/print-' + id + '.webp'} alt={alt} width={360} height={heights[id - 1]}
    decoding="async" loading="lazy" fetchPriority="low" />;
}

function Illustration({ index }: { index: number }) {
  if (index === 1) return <div className="intro-note">
    <Print id={2} alt="雨夜列车" />
    <div><small>2026.10.05</small><h3>雨夜列车</h3><p>散场时，窗外也在下雨。<br />我们沿着站台慢慢走回去。</p></div>
  </div>;
  if (index === 2) return <div className="intro-albums">
    {([10, 9] as const).map(month => <figure key={month}>
      <div><Print id={month === 10 ? 1 : 4} /><Print id={month === 10 ? 2 : 5} /></div>
      <figcaption>2026 年 {month} 月</figcaption>
    </figure>)}
  </div>;
  return <div className="intro-tickets">
    <Print id={2} alt="雨夜列车海报" />
    <Print id={1} alt="海边来信海报" />
    <Print id={3} alt="电影院纸质票根" />
  </div>;
}

function CinemaScene() {
  const [evening, setEvening] = useState(false);
  const [preload, setPreload] = useState(false);
  const [ready, setReady] = useState(false);
  const [failed, setFailed] = useState(false);
  const warm = () => {
    const connection = (navigator as Navigator & { connection?: { saveData?: boolean } }).connection;
    if (!connection?.saveData) setPreload(true);
  };
  const pending = evening && !ready;
  return <>
    <div className="intro-art" data-evening={evening && ready} aria-hidden="true">
      <picture>
        <source media="(max-width: 720px)" srcSet="/cinema/day-mobile.webp" />
        <img src="/cinema/day.webp" alt="" loading="lazy" fetchPriority="high" onLoad={warm} />
      </picture>
      {(preload || evening || ready) && <picture className="intro-dusk">
        <source media="(max-width: 720px)" srcSet="/cinema/dusk-mobile.webp" />
        <img src="/cinema/dusk.webp" alt="" fetchPriority={evening ? 'high' : 'low'} decoding="async"
          onLoad={() => setReady(true)}
          onError={() => { setPreload(false); setReady(false); setEvening(false); setFailed(evening); }} />
      </picture>}
    </div>
    <button type="button" className="intro-light" aria-label={evening ? '切换到白天插画' : '切换到傍晚插画'}
      aria-busy={pending} onClick={() => { setFailed(false); setEvening(!evening); }}>
      {evening ? <Sun size={19} /> : <MoonStars size={19} />}
      {failed ? '重试晚场' : pending ? '正在加载晚场…' : evening ? '日场' : '晚场'}
    </button>
  </>;
}

export default function Introduction({ signedIn }: { signedIn: boolean }) {
  const [feature, setFeature] = useState(0);
  const enter = signedIn ? '/tickets' : '/login';
  useEffect(() => { document.title = 'keepsite · Keep the sight, Keep the site.'; }, []);
  return <main className="introduction">
    <header className="intro-nav">
      <PublicBrand />
      <nav aria-label="产品导航">
        <a href="/download/android?from=about">下载应用</a>
        <a className="intro-sign-in" href={enter}>{signedIn ? '进入票夹' : '登录'}<ArrowRight size={16} /></a>
      </nav>
    </header>
    <section className="intro-hero" aria-labelledby="intro-title">
      <CinemaScene />
      <div className="intro-message">
        <h1 id="intro-title" className="cinema-slogan" lang="en"><Slogan /></h1>
        <p>用一张电影票，记住一场电影。<br />收藏原票与海报，写下感受，按月回看。</p>
        <div className="intro-links">
          <a className="primary-button" href={enter}>{signedIn ? '打开我的票夹' : '开始使用'}<ArrowRight size={18} /></a>
        </div>
      </div>
    </section>
    <section className="intro-features" id="features" aria-label="功能介绍">
      <div className="intro-switch" role="group" aria-label="查看功能示例">
        {features.map(({ title, Icon }, index) => <button type="button" key={title} aria-pressed={feature === index}
          onClick={() => setFeature(index)}><Icon size={20} />{title}</button>)}
      </div>
      <div className="intro-stage" key={feature}>
        <div className="intro-demo"><Illustration index={feature} /></div>
        <div className="intro-description" aria-live="polite">
          <span className="eyebrow">0{feature + 1} / 03</span>
          <h2>{features[feature].heading}</h2>
          <p>{features[feature].copy}</p>
          <a href={enter}>{signedIn ? '回到票夹' : '去登录页体验'}<ArrowRight size={17} /></a>
        </div>
      </div>
    </section>
    <footer className="intro-footer">
      <PublicBrand />
      <div className="intro-contact">
        <a href="https://github.com/ZhezhengJiuhan/keepsite_network-coding" target="_blank" rel="noopener noreferrer">
          <GithubLogo size={19} aria-hidden="true" />GitHub 项目
        </a>
        <a href="mailto:zhezhengjiuhan@gmail.com">
          <EnvelopeSimple size={19} aria-hidden="true" /><span>需求与建议</span>zhezhengjiuhan@gmail.com
        </a>
      </div>
      <a className="intro-account" href={enter}>{signedIn ? '进入票夹' : '登录 / 注册'}</a>
    </footer>
  </main>;
}
