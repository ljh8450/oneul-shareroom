import type { ReactNode } from 'react';
import { kinds, rhythms, slots, styles, topics, ending } from './community';
import type { Draft, Post } from './community';

const scene = {
  MORNING: <><circle cx="42" cy="33" r="16" fill="#f9be55" /><path d="M42 9V4M21 16l-4-4m46 4 4-4M14 33H8m62 0h6" /></>,
  AFTERNOON: <><circle cx="51" cy="24" r="15" fill="#ffcf73" /><path d="M51 4V1M31 9l-3-3m42 3 3-3M29 24h-5m49 0h6" /></>,
  EVENING: <><path d="M46 8c-8 15 9 26 19 18-9 19-38 7-28-12q4-5 9-6Z" fill="#ffe7a2" />
    <path d="M22 13v8m-4-4h8m42-9v5m-2.5-2.5h5" /></>,
  FLEXIBLE: <><circle cx="45" cy="23" r="16" fill="#ffefba" /><path d="M45 13v10l7 3M20 15v7m-3.5-3.5h7" /></>,
};

export function Card({ post, children }: { post: Draft | Post; children?: ReactNode }) {
  return <article className="cb-card" data-slot={post.slot} aria-label={topics[post.topic] + ' ' + kinds[post.kind]}>
    <div className="cb-card-top">
      <div>
        <span>{kinds[post.kind]}</span>
        <h3>{topics[post.topic]}</h3>
      </div>
      <svg aria-hidden="true" viewBox="0 0 88 64" fill="none" stroke="currentColor" strokeWidth="1.8"
        strokeLinecap="round" strokeLinejoin="round">
        {scene[post.slot]}
        <path d="M10 39q17-3 34 6 17-9 34-6v18q-16-2-34 5-18-7-34-5Z" fill="currentColor" />
        <path d="M14 35q16-1 30 8 14-9 30-8v18q-15-1-30 6-15-7-30-6Z" fill="#fffdf5" />
        <path d="M44 44v14m-23-16 13 3m-13 2 9 2m36-7-13 3m13 2-9 2" />
      </svg>
    </div>
    <div className="cb-card-bottom">
      <div className="cb-line"><strong>{rhythms[post.rhythm]} · {slots[post.slot]}</strong>
        <small>{'expiresAt' in post ? ending(post) : '7일 동안 모집'}</small></div>
      <p>{styles[post.style]}</p>
      {children}
    </div>
  </article>;
}

export function Select<T extends string>({ label, value, values, change, all }:
    {label: string; value: T; values: Record<T, string>; change: (value: T) => void; all?: string}) {
  return <label className="cb-field">
    <span>{label}</span>
    <select value={value} onChange={event => change(event.currentTarget.value as T)}>
      {all && <option value="">{all}</option>}
      {(Object.keys(values) as T[]).map(key => <option key={key} value={key}>{values[key]}</option>)}
    </select>
  </label>;
}

export function Segments<T extends string>({ label, values, value, change }:
    {label: string; values: Record<T, string>; value: T; change: (value: T) => void}) {
  return <div className="cb-segments" role="group" aria-label={label}>
    {(Object.keys(values) as T[]).map(key => <button type="button" key={key} aria-pressed={value === key}
      onClick={() => change(key)}>{values[key]}</button>)}
  </div>;
}
