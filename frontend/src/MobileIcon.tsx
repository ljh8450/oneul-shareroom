const paths = {
  trash: 'M3 6h18M9 6V3h6v3m-10 0 1 13q0 2 2 2h8q2 0 2-2l1-13M10 10v7m4-7v7',
  paperclip: 'M20 11 11 20a6 6 0 0 1-8-9l9-9a4 4 0 0 1 6 6l-9 9a2 2 0 0 1-3-3l8-8',
  refresh: 'M20 11a8 8 0 1 0-1.3 5.4M20 4v7h-7',
  heart: 'M12 21 4 13C-2 7 5 0 11 5.5l1 1 1-1C19 0 26 7 20 13Z',
  addFriend: 'M10 12a4 4 0 1 0 0-8 4 4 0 1 0 0 8ZM3 20v-1a6 5 0 0 1 12 0v1m4-14v6m-3-3h6',
  right: 'M9 5l7 7-7 7',
  checkList: 'M10 6h11M10 12h11M10 18h11M2 5l2 2 3-3M2 11l2 2 3-3M2 17l2 2 3-3',
  chat: 'M20 11a8 8 0 0 1-8 8H8l-5 3 1.4-5.6A8.5 8.5 0 1 1 20 11ZM8 9.5h8M8 13h5',
  today: 'M5 5h14q2 0 2 2v12q0 2-2 2H5q-2 0-2-2V7q0-2 2-2ZM7 3v4m10-4v4M3 10h18m-13 5 3 3 5-5',
  team: 'M12 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0ZM2 20v-1a6 5 0 0 1 12 0v1M16 4a4 4 0 0 1 0 8m1 2a6 5 0 0 1 5 5v1',
  bell: 'M5 10a7 7 0 0 1 14 0v3l2 4H3l2-4ZM10 20q2 3 4 0',
  settings: 'M3 7h3m6 0h9M3 17h9m6 0h3M12 7a3 3 0 1 1-6 0 3 3 0 0 1 6 0Zm6 10a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z',
  operations: 'M3 20h18M5 16V9m7 7V4m7 12v-5',
  phone: 'M7 2h10q2 0 2 2v16q0 2-2 2H7q-2 0-2-2V4q0-2 2-2Zm4 17h2',
  download: 'M12 3v12m-5-5 5 5 5-5M4 16v4h16v-4',
  plus: 'M5 12h14M12 5v14',
  microphone: 'M8.5 6a3.5 3.5 0 0 1 7 0v5a3.5 3.5 0 0 1-7 0ZM5 10.5v.5a7 7 0 0 0 14 0v-.5M12 18v3.5M9 21.5h6',
  support: 'M4 13v-2a8 8 0 0 1 16 0v5a4 4 0 0 1-4 4h-3M4 11h2a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-3a2 2 0 0 1 1-2Zm16 0h-2a2 2 0 0 0-2 2v2a2 2 0 0 0 2 2h2',
  inbox: 'M3 14l4-10h10l4 10v6H3Zm0 0h5l2 3h4l2-3h5',
};

export function MobileIcon({ name }: { name: keyof typeof paths }) {
  return <svg className="mobile-icon" aria-hidden="true" viewBox="0 0 24 24" fill="none"
    stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
    <path d={paths[name]} />
  </svg>;
}
