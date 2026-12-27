const paths = {
  lock: 'M6 10h12q2 0 2 2v7q0 2-2 2H6q-2 0-2-2v-7q0-2 2-2zM7.5 10V7a4.5 4.5 0 0 1 9 0v3M12 14v3',
  people: 'M14 21v-2a6 6 0 0 0-12 0v2M8 3a4 4 0 1 0 0 8 4 4 0 1 0 0-8M16 4a3.5 3.5 0 0 1 0 7m1 3q5 1 5 7',
  down: 'm6 9 6 6 6-6', right: 'm9 5 7 7-7 7', left: 'm15 5-7 7 7 7',
  check: 'M4 12l5 5L20 6', close: 'M6 6l12 12M6 18 18 6',
  refresh: 'M21 11a9 9 0 1 0-2 7M21 4v7h-7',
  coffee: 'M3 9h14v5a6 6 0 0 1-6 6H9a6 6 0 0 1-6-6zM17 10h2a3 3 0 0 1 0 6h-2M6 3v2M10 3v2M14 3v2',
  chat: 'M9 18H6l-4 3 1.5-5A9 9 0 0 1 12 3a9 8 0 0 1 0 16H9M8 9h8m-8 4h5',
  time: 'M12 2a10 10 0 1 1 0 20 10 10 0 1 1 0-20M12 6v6l4 2',
  active: 'M5 9v6m7-12v18m7-15v12',
};

export function StudyIcon({ name, size = 17 }: { name: keyof typeof paths; size?: number }) {
  return <svg aria-hidden="true" width={size} height={size} viewBox="0 0 24 24" fill="none"
    stroke="currentColor" strokeWidth={name === 'active' ? 3.2 : 1.9} strokeLinecap="round" strokeLinejoin="round">
    <path d={paths[name]} />
  </svg>;
}

// Local illustrations keep identities consistent across the list, picker and profile.
const portraits = [
  { bg: '#ffe4b8', fur: '#f7a752',
    ears: <><path d="M12 33 13 11q1-4 5-1l11 9h11l10-9q4-3 4 1l1 24"/><path d="m17 22 1-7 6 6m19 0 6-6 1 8" fill="#ed8051"/></>,
    face: <><path d="M24 18l3 6m6-7v6m8-5-2 6" stroke="#cd7736" strokeWidth="3" strokeLinecap="round"/><ellipse cx="33" cy="44" rx="14" ry="10" fill="#fff2d5"/></> },
  { bg: '#dfdff9', fur: '#485478',
    face: <><path d="M13 40q0-18 12-16 5 0 8 6 4-7 10-6 11 0 10 17 0 14-20 14T13 40" fill="#fffdf5"/>
      <path d="m27 40 6-4 6 4-6 4z" fill="#ffac32"/></> },
  { bg: '#ffdada', fur: '#fff9ef',
    ears: <><rect x="15" y="4" width="14" height="37" rx="8" transform="rotate(-8 22 19)"/>
      <rect x="36" y="3" width="14" height="36" rx="8" transform="rotate(10 43 18)"/>
      <path d="m21 10 2 10m21-10-2 10" stroke="#ffb5aa" strokeWidth="5" strokeLinecap="round"/></> },
  { bg: '#d9efcf', fur: '#84c985',
    ears: <><circle cx="19" cy="24" r="12"/><circle cx="46" cy="24" r="12"/></>,
    face: <path d="M16 50q16-13 34 0Q32 61 16 50" fill="#d9f5b8"/> },
  { bg: '#dcebf8', fur: '#fff2d2',
    ears: <path d="M21 17Q9 7 5 32q-1 15 12 6M45 17Q57 7 61 32q1 15-12 6" fill="#a97650"/>,
    face: <ellipse cx="42" cy="31" rx="9" ry="11" fill="#e0af75"/> },
  { bg: '#a9decd', fur: '#fff6df', ears: <><circle cx="17" cy="20" r="9"/><circle cx="49" cy="20" r="9"/></> },
];

export function StudyAvatar({ id }: { id?: string }) {
  const idx = id ? Array.from(id).reduce((n, c) => (n * 31 + c.charCodeAt(0)) >>> 0, 0) % 5 : 5;
  const { bg, fur, ears, face } = portraits[idx];
  const y = idx === 3 ? 25 : idx === 2 ? 37 : 33;
  return <svg className="study-avatar" viewBox="0 0 66 66" aria-hidden="true">
    <circle cx="33" cy="33" r="33" fill={bg}/>
    <g fill={fur}>{ears}<ellipse cx="33" cy={idx === 2 ? 40 : 36} rx="24" ry={idx === 2 ? 18 : 20}/></g>
    {face}
    <g fill="#353e36"><ellipse cx="23" cy={y} rx="2.3" ry="2.8"/><ellipse cx="43" cy={y} rx="2.3" ry="2.8"/></g>
    <g fill="#fe947f" opacity=".73"><ellipse cx="17" cy={y+6} rx="4.2" ry="2.8"/><ellipse cx="49" cy={y+6} rx="4.2" ry="2.8"/></g>
    {idx === 3 ? <path d="M25 35q8 7 16 0" fill="none" stroke="#374936" strokeWidth="2" strokeLinecap="round"/>
      : idx !== 1 && <g transform={'translate(0 ' + (y-33) + ')'}><ellipse cx="33" cy="38" rx="3.1" ry="2.1" fill="#49382b"/>
        <path d="M28 41q2 4 5-1 3 5 5 1" stroke="#49382b" strokeWidth="1.7" fill="none" strokeLinecap="round"/></g>}
  </svg>;
}
