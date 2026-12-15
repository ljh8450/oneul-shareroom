const dateTime = new Intl.DateTimeFormat('ko-KR', {
  dateStyle: 'medium', timeStyle: 'short', timeZone: 'Asia/Seoul',
});
const inputTime = new Intl.DateTimeFormat('sv-SE', {
  dateStyle: 'short', timeStyle: 'short', timeZone: 'Asia/Seoul',
});

export const toInputTime = (value: string | null) => value ? inputTime.format(new Date(value)).replace(' ', 'T') : '';
export const fromInputTime = (value: string) => value ? value + (value.length === 16 ? ':00' : '') + '+09:00' : null;

export function SeoulDate({ value }: { value: string }) {
  return <time dateTime={value}>{dateTime.format(new Date(value))} · 서울</time>;
}

export function DayTime({ value, date }: { value: string; date: string }) {
  const local = toInputTime(value);
  return local.startsWith(date)
    ? <time dateTime={value} aria-label={local.replace('T', ' ') + ' 서울'}>{local.slice(11)}</time>
    : <SeoulDate value={value} />;
}
