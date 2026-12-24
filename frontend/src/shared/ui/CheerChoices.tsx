import './cheerChoices.css';

const icons = {
  spark: 'M10 4l2.4 6.6L19 13l-6.6 2.4L10 22l-2.4-6.6L1 13l6.6-2.4L10 4ZM19 2v6m-3-3h6',
  trophy: 'M6 3h12v6a6 6 0 0 1-12 0V3Zm0 2H2v2q0 5 5 5m11-7h4v2q0 5-5 5m-5 3v6m-5 0h10',
  send: 'M21 3 3 10l7 4 4 7 7-18Zm-11 11L21 3',
  heart: 'M12 21C8 17.5 2 13 2 8a5.5 5.5 0 0 1 10-3 5.5 5.5 0 0 1 10 3c0 5-6 9.5-10 13Z',
  check: 'M5 12l4 4L19 6',
};

export function CheerIcon({ name }: { name: keyof typeof icons }) {
  return <svg aria-hidden="true" width="19" height="19" viewBox="0 0 24 24" fill="none"
    stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round"><path d={icons[name]} /></svg>;
}

export const cheerText = { CHEER: '응원해요', CONGRATS: '달성을 축하해요' };
export type CheerCode = keyof typeof cheerText;
const cheerPhrases = Object.values(cheerText);

export function CheerSymbol({ phrase }: { phrase: string }) {
  const icon = phrase === cheerText.CHEER ? 'spark' : phrase === cheerText.CONGRATS ? 'trophy' : 'heart';
  return <span className={'cheer-symbol ' + icon}><CheerIcon name={icon} /></span>;
}

export function CheerChoices({ phrase, say }: { phrase: string; say: (phrase: string) => void }) {
  return <div className="cheer-choices" role="group" aria-label="응원 문구">
    {cheerPhrases.map(p => <button key={p} type="button" aria-pressed={p === phrase} onClick={() => say(p)}>
      <CheerSymbol phrase={p} />{p}
      {p === phrase && <span className="cheer-check"><CheerIcon name="check" /></span>}
    </button>)}
  </div>;
}
