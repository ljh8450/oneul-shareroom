import type { PersonalTask } from './todayApi';

type Item = Pick<PersonalTask, 'id' | 'title' | 'completedAt'>;

// Hand-labelled synthetic examples for cold starts, not measured population averages.
// Fit a small nearest-neighbour regressor in memory when the owner requests a plan.
const examples: [string, number][] = [
  ['이메일 확인 답장', 10], ['일정 확인 회의 시간 조율', 10], ['자료 제출 업로드', 10],
  ['내일 계획 세우기', 15], ['오늘 회고 일기 쓰기', 15], ['회의록 정리 공유', 20],
  ['영어 단어 20개 암기', 15], ['토익 영어 단어 복습', 20], ['영어 듣기 연습', 25],
  ['독서 책 20쪽 읽기', 30], ['논문 읽고 요약하기', 60], ['독후감 쓰기', 40],
  ['수학 문제 10개 풀이', 40], ['확률과 통계 개념 복습', 30], ['수학 오답 노트 정리', 25],
  ['기출 문제 풀이', 50], ['모의고사 한 회 풀기', 80], ['온라인 강의 듣기', 45],
  ['필기 정리', 20], ['시험 범위 총정리', 60], ['발표 자료 조사', 40],
  ['팀 발표 자료 슬라이드 제작', 60], ['발표 연습', 20], ['보고서 초안 작성', 60],
  ['자기소개서 작성', 50], ['이력서 수정', 30], ['면접 질문 준비', 35],
  ['코딩 테스트 알고리즘 문제 풀기', 50], ['코드 리뷰', 30], ['프로젝트 기능 구현', 75],
  ['read a chapter', 30], ['review notes', 20], ['write a report', 60],
  ['practice problems', 45], ['prepare slides', 55], ['check email', 10],
];

function duration(title: string) {
  // Ignore wall-clock times (e.g. 15시 30분), dates and quarterly labels.
  const text = title.normalize('NFKC').toLowerCase().replace(/\d{1,2}\s*시\s*\d{1,2}\s*분/g, '');
  const hours = text.match(/(?:^|[^\d.:])(\d{1,2}(?:\.\d+)?)\s*(?:시간|hours?\b)/);
  let minutes: number;
  if (hours) {
    const extra = text.slice(hours.index! + hours[0].length).trimStart();
    const more = extra.match(/^(\d{1,2})\s*(?:분|min(?:ute)?s?\b)/);
    minutes = Math.round(Number(hours[1]) * 60) + (/^반(?:\s|$)/.test(extra) ? 30 : Number(more?.[1] ?? 0));
  } else {
    const amount = text.match(/(?:^|[^\d.:])(\d{1,4})\s*(?:분(?!기|의)|min(?:ute)?s?\b)/);
    minutes = Number(amount?.[1] ?? 0);
  }
  if (minutes > 0 && minutes <= 1440) return minutes;
}

// Words and character bigrams let Korean titles match despite spacing and particles.
function features(title: string) {
  const text = title.normalize('NFKC').toLowerCase();
  const words = text.match(/\p{Letter}+/gu) ?? [];
  const grams = new Set<string>(words);
  const letters = words.join('');
  for (let i = 1; i < letters.length; i++) grams.add(letters.slice(i - 1, i + 1));
  const count = text.match(/(\d{1,4})\s*(문제|문항|페이지|쪽|개|문장|단어)/);
  return { grams, count: Number(count?.[1]) || 0, unit: count?.[2] };
}

const seeds = examples.map(([title, minutes]) => ({ ...features(title), minutes, personal: false }));

function estimate(title: string, samples: typeof seeds) {
  const target = features(title);
  const neighbours: { weight: number; minutes: number }[] = [];
  for (const sample of samples) {
    let hits = 0;
    for (const token of target.grams) if (sample.grams.has(token)) hits++;
    if (!hits) continue;
    const similarity = hits / Math.sqrt(target.grams.size * sample.grams.size);
    // Ignore incidental overlaps, e.g. one common syllable in two long titles.
    if (similarity < 0.18) continue;
    const weight = similarity ** 3 * (sample.personal ? 4 : 1);
    const ratio = sample.count && target.count && target.unit === sample.unit
      ? Math.sqrt(target.count / sample.count) : 1;
    neighbours.push({ weight, minutes: sample.minutes * Math.min(2, Math.max(0.5, ratio)) });
  }
  if (!neighbours.length) return 30;
  const nearest = neighbours.sort((a, b) => b.weight - a.weight).slice(0, 3);
  const total = nearest.reduce((sum, item) => sum + item.weight * item.minutes, 0);
  return Math.max(5, Math.round(total / nearest.reduce((sum, item) => sum + item.weight, 0) / 5) * 5);
}

// All inputs are the signed-in user's current day. No task text or fitted model is persisted.
// Estimates are total target minutes per unfinished item, including existing work.
export function suggestFocus(tasks: readonly Item[], seconds: Readonly<Record<string, number>>): Record<string, number> {
  const samples = [...seeds];
  const recorded = (id: string) => Number.isFinite(seconds[id]) ? Math.max(0, seconds[id]) : 0;
  for (const task of tasks) {
    const minutes = recorded(task.id) / 60;
    if (task.completedAt && minutes >= 1 && minutes <= 1440) {
      samples.push({ ...features(task.title), minutes, personal: true });
    }
  }
  return Object.fromEntries(tasks.filter(task => !task.completedAt).map(task => {
    const minutes = duration(task.title) ?? estimate(task.title, samples);
    return [task.id, Math.min(1440, Math.max(minutes, Math.ceil(recorded(task.id) / 60)))];
  }));
}
