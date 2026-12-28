import { useEffect, useRef, useState } from 'react';
import type { CSSProperties } from 'react';
import type { CallView } from './meetingCall';
import './callGallery.css';

export function Playback({ stream, label, sound = false }: {
  stream: MediaStream; label: string; sound?: boolean;
}) {
  const element = useRef<HTMLMediaElement | null>(null);
  const [blocked, setBlocked] = useState(false);
  useEffect(() => {
    const player = element.current;
    if (!player) return;
    let active = true;
    player.srcObject = stream;
    void player.play().then(() => { if (active) setBlocked(false); }).catch(() => { if (active) setBlocked(true); });
    return () => { active = false; player.srcObject = null; };
  }, [stream]);
  const attach = (node: HTMLMediaElement | null) => { element.current = node; };
  return <>
    {sound ? <audio data-meeting-audio ref={attach} autoPlay aria-label={label} />
      : <video ref={attach} muted playsInline autoPlay aria-label={label} />}
    {blocked && <button className="team-secondary call-replay" type="button"
      onClick={() => void element.current?.play().then(() => setBlocked(false)).catch(() => setBlocked(true))}>{label} 재생</button>}
  </>;
}

const icons = {
  camera: 'M3 6h12v12H3zM15 10l6-3v10l-6-3',
  screen: 'M2 4h20v13H2zM12 17v4M8 21h8',
  gallery: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  expand: 'M9 3H3v6M15 3h6v6M9 21H3v-6M15 21h6v-6',
  close: 'M5 5l14 14M19 5 5 19',
};

function Icon({ name }: { name: keyof typeof icons }) {
  return <svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8"
    strokeLinecap="round" strokeLinejoin="round"><path d={icons[name]} /></svg>;
}

function feeds(view: CallView, names: (id: string) => string, source: 'screen' | 'camera') {
  const label = source === 'screen' ? '공유 화면' : '카메라';
  const result = view.peers.flatMap(peer => {
    const stream = peer.streams[source];
    const name = names(peer.membershipId);
    return stream && peer[source] ? [{ key: peer.id + source, stream, source, name, label: name + ' ' + label }] : [];
  });
  const local = view.local[source];
  if (local) result.push({ key: source, stream: local, source, name: '나',
    label: source === 'camera' ? '내 카메라 미리보기' : '내 공유 화면' });
  return result;
}

export function CallGallery({ view, names, stopSharing }: {
  view: CallView; names: (id: string) => string; stopSharing: () => void;
}) {
  const screens = feeds(view, names, 'screen');
  const remote = screens.find(feed => feed.key !== 'screen');
  const cameras = feeds(view, names, 'camera');
  const tiles = [...screens, ...cameras];
  const presenters = view.peers.filter(peer => peer.screen);
  const gallery = useRef<HTMLDialogElement>(null);
  const expandButton = useRef<HTMLButtonElement>(null);
  const [expanded, setExpanded] = useState(false);
  const [choice, setChoice] = useState<string | null>(null);
  const [zoomedKey, setZoomedKey] = useState<string | null>(null);
  const selected = tiles.find(tile => tile.key === choice);
  // Automatically spotlight a single presenter. Explicit choices survive roster updates.
  const featured = choice === 'gallery' ? undefined : selected ?? (screens.length === 1 ? screens[0] : undefined);
  const target = tiles.length === 1 ? tiles[0] : featured;
  const zoomed = expanded && target && target.key === zoomedKey;
  useEffect(() => {
    if (!tiles.length) { setExpanded(false); setChoice(null); }
    else if (choice && choice !== 'gallery' && !selected) setChoice(null);
    if (!expanded || zoomedKey !== target?.key) setZoomedKey(null);
  }, [tiles.length, choice, selected?.key, expanded, zoomedKey, target?.key]);

  function toggleSize() {
    const dialog = gallery.current;
    if (!dialog) return;
    // Switch the existing dialog between inline and modal. Moving a video into a
    // separate preview would create an extra player and restart playback.
    dialog.close();
    if (expanded) dialog.show();
    else dialog.showModal();
    setExpanded(!expanded);
    expandButton.current?.focus({ preventScroll: true });
    dialog.scrollTop = 0;
  }

  function focusTile(key: string) {
    setChoice(key);
    requestAnimationFrame(() => {
      if (!gallery.current) return;
      gallery.current.scrollTop = 0;
      if (!expanded && gallery.current.getBoundingClientRect().top < 0) gallery.current.scrollIntoView({ block: 'start' });
    });
  }

  return <>
    {!!presenters.length && <div className="team-meta call-presentation">
      <span>{presenters.length === 1 && !view.local.screen
        ? names(presenters[0].membershipId) + '님이 화면을 공유하고 있어요.'
        : (presenters.length + Number(!!view.local.screen)) + '명이 화면을 공유하고 있어요.'}</span>
      {remote && <a className="team-text-link" href="#meeting-shared-screen"
        onClick={() => setChoice(remote.key)}>공유 화면 보기</a>}
    </div>}
    {!!tiles.length && <div id={remote ? 'meeting-shared-screen' : undefined} tabIndex={-1}>
      <dialog className="call-gallery" open ref={gallery} aria-label="통화 영상" data-expanded={expanded || undefined}
        onClose={event => event.stopPropagation()}
        onCancel={event => { event.stopPropagation(); event.preventDefault(); if (expanded) toggleSize(); }}>
        <div className="call-toolbar">
          <div>{!!screens.length && <span><Icon name="screen" />화면 {screens.length}</span>}
            {!!cameras.length && <span><Icon name="camera" />카메라 {cameras.length}</span>}</div>
          <div>
            {tiles.length > 1 && <button type="button" aria-pressed={!featured}
              onClick={() => focusTile('gallery')}><Icon name="gallery" />갤러리</button>}
            {expanded && target && <button type="button" aria-pressed={!!zoomed}
              onClick={() => setZoomedKey(zoomed ? null : target.key)}>{zoomed ? '원래 크기' : '2배 확대'}</button>}
            <button type="button" ref={expandButton} onClick={toggleSize}>
              <Icon name={expanded ? 'close' : 'expand'} />{expanded ? '축소' : '전체 화면'}
            </button>
            {expanded && view.local.screen && <button type="button" className="call-stop" onClick={stopSharing}>공유 중지</button>}
          </div>
        </div>
        <div className="call-grid" data-focused={!!featured || undefined} data-count={tiles.length}>
          {tiles.map(tile => {
            const active = tile === featured;
            const single = tiles.length === 1;
            const columns = featured ? Math.max(3, Math.min(6, tiles.length - 1))
              : tile.source === 'screen' ? screens.length : Math.min(4, cameras.length);
            const action = single ? (expanded ? '축소' : '전체 화면') : active ? '갤러리로 돌아가기' : '크게 보기';
            return <div className="call-feed" key={tile.key} data-source={tile.source} data-featured={active || undefined}
              data-zoomed={(zoomed && tile === target) || undefined}
              style={{ '--span': columns === 5 ? 3 : 12 / Math.max(1, columns) } as CSSProperties}>
              <div className="call-viewport"><Playback label={tile.label} stream={tile.stream} /></div>
              <button type="button" title={tile.label + ' ' + action} aria-label={tile.label + ' ' + action}
                onClick={() => single ? toggleSize() : focusTile(active ? 'gallery' : tile.key)}>
                <Icon name={tile.source} /><span>{tile.name}</span>
                {tile.source === 'screen' && <small>화면</small>}
                <Icon name={single && expanded ? 'close' : active && !single ? 'gallery' : 'expand'} />
              </button>
            </div>;
          })}
        </div>
      </dialog>
    </div>}
  </>;
}
