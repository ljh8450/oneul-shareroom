import assert from 'node:assert/strict';
import test from 'node:test';
import { key, loadDemo, sample, takePreparation } from '../frontend/src/demo/planner.ts';
import { addTeam, connect, defaultUnread, example, examples, invite, markChat, modes, send, updateFriend, validExamples } from '../frontend/src/demo/social.ts';

test('example sizes have unique names and every simulated notice has a matching destination', () => {
  const presets = examples();
  assert(validExamples(presets));
  assert.deepEqual(modes.map(defaultUnread), [0,4,13]);
  assert.deepEqual(modes.map(m => {
    const data = presets[m];
    assert.equal(defaultUnread(m), data.notices.filter(n => n.unread).length);
    assert.equal(new Set(data.teams.map(t => t.name)).size,data.teams.length);
    assert.equal(new Set(data.people.map(p => p.name)).size,data.people.length);
    for (const team of data.teams) assert.equal(new Set(team.members).size,team.members.length);
    for (const n of data.notices) {
      if (n.target === '요청' || n.target === '대화') {
        assert(data.people.some(p => p.name === n.source && p.pending === (n.target === '요청')));
      } else assert(data.teams.some(t => t.name === n.source));
    }
    return [data.teams.length,data.people.filter(p => !p.pending).length,data.notices.length];
  }),[[0,0,0],[4,5,6],[41,37,42]]);
});

test('create, befriend and invite once, with reset isolated to the chosen example', () => {
  const presets = examples();
  const original = presets['데이터 없음'];
  const joined = addTeam(original,'독서 모임');
  assert.equal(addTeam(joined,'독서 모임'), joined);
  assert.equal(invite(joined,joined.teams[0],'다온'),joined);
  const connected = connect(joined,'다온',true);
  assert.equal(connect(connected,'다온',true),connected);
  const invited = invite(connected,connected.teams[0],'다온');
  assert.deepEqual(invited.teams[0].members,['하루','다온']);
  assert.equal(invite(invited,invited.teams[0],'다온'),invited);
  assert.equal(invited.notices[0].target,'멤버');
  assert.equal(invited.notices[0].source,'독서 모임');
  assert(!presets['보통'].people.some(p => p.name === '다온'));
  assert.deepEqual(example('데이터 없음'),original);
  const normal = presets['보통'];
  assert.equal(invite(normal,normal.teams[1],'지우'),normal);
});

test('request decisions, private notes, chat, cheers and unread counts agree', () => {
  const initial = example('보통');
  const request = initial.people.find(p => p.pending);
  const rejected = connect(initial,request.name,false);
  assert(!rejected.people.some(p => p.name === request.name));
  assert(!rejected.notices.some(n => n.source === request.name));
  const accepted = connect(initial,request.name,true);
  assert(!accepted.people[0].pending);
  const edited = updateFriend(accepted,{...accepted.people[0],note:'책방'});
  const chatted = send(edited,edited.people[0],'  반가워요!  ');
  const cheered = send(chatted,chatted.people[0],'오늘도 힘내요!',true);
  assert.equal(cheered.people[0].note,'책방');
  assert.equal(cheered.people[0].messages.at(-3).text,'반가워요!');
  assert.equal(cheered.people[0].messages.at(-1).text,cheered.notices[0].title);
  assert.equal(cheered.notices[0].kind,'응원');
  assert(cheered.notices[0].unread);
  assert(!JSON.stringify(cheered.notices).includes('책방'));
  const read = markChat(cheered,request.name);
  assert(!read.notices.some(n => n.unread && n.source === request.name));
  assert(read.notices.some(n => n.unread));
  assert.deepEqual(markChat(read,request.name),read);
});

test('invalid social data never discards the planner; saved scenarios stay in its tab key', () => {
  const demo = takePreparation(sample('2026-12-31'),'2026-12-31');
  const all = { ...demo, examples: examples() };
  const old = Object.getOwnPropertyDescriptor(globalThis, 'sessionStorage');
  try {
    Object.defineProperty(globalThis,'sessionStorage',{ configurable:true,value:{getItem(name) {
      assert.equal(name,key);
      return JSON.stringify(all);
    }}});
    assert.deepEqual(loadDemo(),all);
    all.examples['많음'].people[0].messages = [null];
    assert.deepEqual(loadDemo(),demo);
  } finally {
    if (old) Object.defineProperty(globalThis,'sessionStorage',old);
    else delete globalThis.sessionStorage;
  }
});
