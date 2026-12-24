import { useContext, useRef, useState } from 'react';
import { DraftGuard, requestLeave } from '../../app/DraftGuard';
import { Camera, FolderPlus, Images, Plus, PencilSimple } from '@phosphor-icons/react';
import WebDialog from '../../WebDialog';
import { useAlbums } from './AlbumCatalog';
import { navigate } from '../../navigation';

export default function AddMenu({ start }: { start: (file: File) => void }) {
  const [open, setOpen] = useState(false);
  const guard = useContext(DraftGuard);
  const { openAlbum, enabled, catalog, busy } = useAlbums();
  const button = useRef<HTMLButtonElement>(null);
  const album = useRef<HTMLInputElement>(null), camera = useRef<HTMLInputElement>(null);
  const choose = (input: HTMLInputElement) => {
    const file = input.files?.[0];
    input.value = '';
    if (file) { setOpen(false); requestLeave(guard, () => start(file)); }
  };
  return <>
    <button type="button" className="mobile-upload" aria-label="添加" aria-haspopup="dialog" ref={button}
      onClick={() => setOpen(true)}><Plus size={26} weight="bold" /></button>
    <WebDialog open={open} title="添加" onOpenChange={setOpen} returnFocus={button}>
      <div className="add-actions">
        <button onClick={() => album.current?.click()}><Images />从相册选择电影票</button>
        <button onClick={() => camera.current?.click()}><Camera />相机添加电影票</button>
        {enabled && <button disabled={!catalog || busy} onClick={() => { setOpen(false); openAlbum('create', []); }}><FolderPlus />创建收藏夹</button>}
        <button onClick={() => { setOpen(false); requestLeave(guard, () => navigate('/tickets/new')); }}><PencilSimple />打开录入页</button>
        <input type="file" ref={album} hidden aria-label="从相册选图" accept="image/jpeg,image/png,image/webp"
          onChange={e => choose(e.target)} />
        <input type="file" ref={camera} hidden aria-label="拍摄原票" accept="image/*" capture="environment"
          onChange={e => choose(e.target)} />
      </div>
      <button className="secondary-button wide" onClick={() => setOpen(false)}>取消</button>
    </WebDialog>
  </>;
}
