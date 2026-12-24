import assert from 'node:assert/strict';
import test from 'node:test';
import {groupFeedback} from '../frontend/src/features/meeting/live/feedbackGroups.ts';

const row = (id, overrides={}) => ({
  id: String(id), kind: 'QUESTION', body: '일정은 언제인가요?', version: 1,
  status: 'OPEN', anchor: { kind: 'MEETING' }, ...overrides,
});

test('empty and singleton results keep their original references',()=>{
  const item = row(1);
  for (const order of ['TEXT','LOCATION','STATUS']) {
    assert.deepEqual(groupFeedback([],order),[]);
    const [only] = groupFeedback([item],order);
    assert.equal(only.group[0],item);
    assert.equal(only.heading,order!=='TEXT');
  }
});

test('location separates source/version, page, paragraph and coordinates even for identical text',()=>{
  const anchor = {kind:'DOCUMENT', referenceId:'doc',versionId:'file',sourceVersion:1,pageOrSlide:1,paragraph:'1',x:0,y:0};
  const items = [{}, {kind:'SLIDE'}, {referenceId:'other'}, {versionId:'file-v2'}, {sourceVersion:2},
    {pageOrSlide:2}, {paragraph:'2'}, {x:0.001}, {y:0.001}].map((override,i)=>row(i,{anchor:{...anchor,...override}}));
  items.push(row(9,{anchor,kind:'FEEDBACK'}),row(10,{anchor,body:'다른 질문'}));
  const sections = groupFeedback(items,'LOCATION');
  assert.equal(sections.filter(s=>s.heading).length,9);
  assert.equal(sections.length,11);
  assert.equal(groupFeedback(items,'TEXT').length,3);
});

test('100 users keep all selected IDs and exact versions when changing grouping',()=>{
  const items = Array.from({length:100},(_,i)=>row(i,{
    authorMembershipId:'member-'+i, version:i+1,
    kind:i%3?'QUESTION':'FEEDBACK',status:i%5?'OPEN':'RESOLVED',
    anchor:{kind:'SLIDE',referenceId:'slides',sourceVersion:3,pageOrSlide:i%8+1},
  }));
  const original = structuredClone(items);
  for (const order of ['TEXT','LOCATION','STATUS']) {
    const groups = groupFeedback(items,order);
    assert.equal(new Set(groups.map(s=>s.key)).size,groups.length);
    const actual = groups.flatMap(s=>s.group);
    assert.equal(actual.length,100);
    assert.deepEqual(new Set(actual),new Set(items));
    for (const {group} of groups)
      assert.ok(group.every(item=>item.kind===group[0].kind && item.body===group[0].body));
    if (order==='STATUS')
      assert.deepEqual(groups.filter(s=>s.heading).map(s=>s.group[0].status),['OPEN','RESOLVED']);
    if (order==='LOCATION') assert.equal(groups.filter(s=>s.heading).length,8);
  }
  assert.deepEqual(items,original);
});
