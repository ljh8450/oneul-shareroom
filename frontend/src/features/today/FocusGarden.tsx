import { useEffect, useRef } from 'react';
import './garden.css';

const steps = ['씨앗', '새싹', '잎새', '꽃봉오리', '첫 꽃'];
const at = [0, 1, 25, 50, 100];

export function gardenProgress(seconds: number) {
  const minutes = Math.floor(seconds / 60);
  const stage = at.filter(t => minutes >= t).length - 1;
  const blooms = Math.floor(minutes / 100);
  const goal = blooms ? (blooms + 1) * 100 : at[stage + 1];
  const name = blooms ? '꽃 ' + blooms.toLocaleString('ko-KR') + '송이' : steps[stage];
  const next = blooms ? '다음 꽃' : steps[stage + 1];
  const gap = next + '까지 ' + (goal - minutes) + '분';
  const filled = blooms ? (minutes % 100) : minutes;
  return { stage, minutes, blooms, name, gap, filled };
}

function Flower({ x, y, color, size }: { x: number; y: number; color: string; size: number }) {
  return <g transform={`translate(${x} ${y}) scale(${size})`}>
    {[0,72,144,216,288].map(a => <ellipse key={a} rx="8" ry="10" cy="-9" transform={'rotate(' + a + ')'} fill={color}/>)}
    <circle r="7.3" fill="#ffdb61" stroke="#fff0af" strokeWidth="1.8"/>
  </g>;
}

function Plant({ stage, blooms = 1 }: { stage: number; blooms?: number }) {
  const top = [75,54,37,29,24][stage];
  return <svg viewBox="0 0 100 108" className="garden-plant" aria-hidden="true">
    <ellipse cx="50" cy="100" rx="34" ry="5" fill="#115d47" opacity=".13"/>
    {stage >= 3 && <path d="M14 27l2 5 5 2-5 2-2 6-2-6-5-2 5-2zM79 10l1.8 4.5 4.5 1.8-4.5 1.8L79 23l-1.8-4.9-4.5-1.8 4.5-1.8z" fill="#eda534"/>}
    <path d="M25 73h50l-5 21q-1 6-7 6H37q-6 0-7-6z" fill="#d46c46"/>
    <path d="M25 73h40l-4 20q-1 4-6 4H32l-2-3z" fill="#f49a64"/>
    <rect x="20" y="68" width="60" height="11" rx="5" fill="#f9b17d"/>
    <ellipse cx="50" cy="69" rx="28" ry="5" fill="#985534" stroke="#fac49b" strokeWidth="3"/>
    <g fill="#6f392a"><circle cx="42" cy="86" r="1.9"/><circle cx="58" cy="86" r="1.9"/></g>
    <path d="M47 88q3 4 6 0" fill="none" stroke="#6f392a" strokeWidth="1.9" strokeLinecap="round"/>
    {stage === 0 ? <g>
      <path d="M40 67q1-11 16-15 10 16-6 18z" fill="#edb356"/>
      <path d="M50 60l6-8" stroke="#ffdd92" strokeWidth="3" strokeLinecap="round"/>
      <path d="M50 28q14 19 0 20-14-1 0-20" fill="#68c8c6"/>
    </g> : <>
      <path d={'M50 69 Q47 54 50 ' + top} fill="none" stroke="#247953" strokeWidth="4.6" strokeLinecap="round"/>
      <path d="M49 61Q22 66 19 42 41 38 49 61Z" fill="#42a563"/>
      <path d="M50 57Q77 62 81 36 58 34 50 57Z" fill="#72bb4d"/>
      <path d="M29 49l19 12m3-4 18-12" fill="none" stroke="#20734f" opacity=".6" strokeWidth="2" strokeLinecap="round"/>
      {stage >= 2 && <path d="M50 43Q28 40 30 21 50 23 50 43M51 37Q53 17 71 20 67 38 51 37" fill="#339761"/>}
      {stage === 3 && <><path d="M40 21l4-12 6 5 6-5 4 12q0 12-10 12t-10-12" fill="#fb856e"/>
        <path d="M39 25l11 5 11-5q-2 10-11 10t-11-10" fill="#247953"/></>}
      {stage === 4 && <>
        <Flower x={50} y={23} size={1.07} color="#fa806a"/>
        {blooms >= 2 && <Flower x={25} y={41} size={.68} color="#ffbd4e"/>}
        {blooms >= 3 && <Flower x={77} y={38} size={.72} color="#ae94df"/>}
      </>}
    </>}
  </svg>;
}

export function FocusGarden({ seconds }: { seconds: number }) {
  const { stage, minutes, blooms, name, gap, filled } = gardenProgress(seconds);
  const box = useRef<HTMLDialogElement>(null);
  const before = useRef({stage, blooms});
  const signal = useRef<HTMLSpanElement>(null);
  useEffect(() => {
    if (stage > before.current.stage || blooms > before.current.blooms) {
      const node = signal.current!;
      node.textContent = blooms ? '꽃이 한 송이 더 피었어요!' : '집중 정원이 자랐어요. ' + name;
      if (blooms === 1) node.textContent = '첫 꽃이 피었어요!';
      const timeout = window.setTimeout(() => {node.textContent = '';}, 5000);
      before.current = {stage, blooms};
      return () => {window.clearTimeout(timeout); node.textContent = '';};
    }
    before.current = {stage, blooms};
  }, [stage, blooms, name]);
  const total = (minutes >= 60 ? Math.floor(minutes / 60) + '시간 ' : '') + minutes % 60 + '분';
  return <>
    <button type="button" className="focus-garden" data-stage={stage} aria-haspopup="dialog"
      aria-label={'집중 정원 · ' + name + ' · ' + gap} onClick={() => box.current?.showModal()}>
      <Plant key={stage + '-' + blooms} stage={stage} blooms={blooms}/>
      <span className="garden-copy"><strong>{name}</strong><span>{gap}</span>
        <span className="garden-track"><i style={{width: filled + '%'}}/></span></span>
      <svg width="16" height="16" viewBox="0 0 16 16" aria-hidden="true">
        <path d="M6 3l5 5-5 5" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round"/>
      </svg>
    </button>
    <span className="garden-earned" role="status" ref={signal}/>
    <dialog ref={box} className="team-dialog garden-dialog" aria-labelledby="garden-title">
      <header><h2 id="garden-title">집중 정원</h2>
        <button type="button" aria-label="닫기" onClick={() => box.current?.close()}>
          <svg width="20" height="20" viewBox="0 0 20 20" aria-hidden="true"><path d="M4 4l12 12M16 4 4 16" stroke="currentColor" strokeWidth="2" strokeLinecap="round"/></svg>
        </button></header>
      <div className="garden-scene">
        <Plant stage={stage} blooms={blooms}/>
        <strong>{name}</strong>
        <span>누적 집중 <b>{total}</b></span>
      </div>
      <div className="garden-next"><strong>{gap}</strong><span>{filled} / 100분</span></div>
      <div className="garden-track"><i style={{width: filled + '%'}}/></div>
      <ol>{steps.map((label, i) =>
        <li key={label} data-reached={i <= stage} aria-current={i === stage ? 'step' : undefined}>
          <Plant stage={i}/><b>{label}</b><span>{at[i]}분</span>
        </li>)}</ol>
      <p>오늘과 같이 공부에서 집중한 시간이 쌓여요. 100분마다 꽃이 한 송이씩 피고, 쉬는 날에도 그대로 남아요.</p>
      <small>내 정원과 전체 누적 시간은 나만 볼 수 있어요.</small>
    </dialog>
  </>;
}
