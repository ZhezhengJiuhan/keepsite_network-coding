import { useState } from 'react';
import { EnvelopeSimple, CaretRight, Sparkle } from '@phosphor-icons/react';
import type { Ticket } from '../../data';
import WebDialog from '../../WebDialog';
import Link from '../../app/Link';
import { processingLabels } from './processing';
import { useAlbums } from './AlbumCatalog';

function Info({ ticket }: { ticket: Ticket }) {
  const time = new Date(ticket.createdAt);
  const status = [
    processingLabels[ticket.processing.status],
    !ticket.fields.title && '待补片名',
    ticket.media.original.cloudStatus !== 'saved' && '原票尚未云存',
    ticket.media.poster && ticket.media.poster.cloudStatus !== 'saved' && '海报尚未云存',
  ].filter(Boolean).join(' · ');
  return <Link to={'/tickets/' + encodeURIComponent(ticket.id)} className="activity-row">
    <span><b>{ticket.fields.title || '片名待补充'}</b>
      <small>{Number.isFinite(time.getTime()) ? time.toLocaleString('zh-CN', {
        year: 'numeric', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit', hour12: false,
      }) : ''} 添加 · {status}</small></span><CaretRight />
  </Link>;
}

export default function Inbox({ tickets, notice }: { tickets: Ticket[]; notice: string }) {
  const [open, setOpen] = useState(false);
  const [onlyTasks, setOnlyTasks] = useState(false);
  const [limit, setLimit] = useState(20);
  const { enabled } = useAlbums();
  const tasks = open ? tickets.filter(t => !['ready', 'no_match'].includes(t.processing.status) || !t.fields.title.trim() || t.media.original.cloudStatus !== 'saved' ||
    t.media.poster && t.media.poster.cloudStatus !== 'saved') : [];
  const feed = onlyTasks ? tasks : tickets;
  return <>
    <button className="icon-button inbox-button" aria-label="站内信" aria-haspopup="dialog" onClick={() => setOpen(true)}>
      <EnvelopeSimple size={24} />
    </button>
    <WebDialog title="站内信" open={open} onOpenChange={setOpen}>
      <section className="inbox">
        <div className="inbox-edition"><b><Sparkle weight="fill" /> 新版票夹 · 0.2.3</b>
          <p>{enabled ? '点亮星标，把喜欢的电影放在首页。收藏夹可以按旅行、朋友或主题整理。'
            : '点年份或月份回看电影。在票夹右上角可以切换大图和紧凑视图。'}</p></div>
        {notice && <div className="inbox-notice"><b>系统提醒</b><p>{notice}</p></div>}
        <div className="layout-options">
          <button aria-pressed={!onlyTasks} onClick={() => { setOnlyTasks(false); setLimit(20); }}>最近动态</button>
          <button aria-pressed={onlyTasks} onClick={() => { setOnlyTasks(true); setLimit(20); }}>待处理 {tasks.length}</button>
        </div>
        {feed.slice(0, limit).map(ticket => <Info key={ticket.id} ticket={ticket} />)}
        {feed.length > limit && <button className="text-button" onClick={() => setLimit(max => max + 20)}>查看更多</button>}
        {!feed.length && <p className="quiet-inbox">{onlyTasks ? '没有待处理的电影票' : '还没有录入记录'}</p>}
      </section>
    </WebDialog>
  </>;
}
