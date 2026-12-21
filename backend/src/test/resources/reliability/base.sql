INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name,created_at,deleted_at)
SELECT synthetic.key('user',n),issuer,'load-'||n,'synthetic '||n,anchor-days*interval '1 day',
       CASE WHEN blocks=0 AND n=10 THEN anchor-interval '1 day' END
FROM synthetic.person, synthetic.run;

INSERT INTO teams(id,name,created_at)
SELECT synthetic.key('team',t),'room '||t,anchor-days*interval '1 day'
FROM synthetic.member, synthetic.run WHERE pos=1;
INSERT INTO memberships(id,team_id,account_id,role,joined_at)
SELECT synthetic.key('member',t*100+pos),synthetic.key('team',t),synthetic.key('user',n),
       CASE WHEN pos=1 THEN 'LEADER' ELSE 'MEMBER' END,anchor-days*interval '1 day'
FROM synthetic.member, synthetic.run;
INSERT INTO memberships(id,team_id,account_id,role,joined_at,revoked_at)
SELECT synthetic.key('former',8),synthetic.key('team',1),synthetic.key('user',8),'MEMBER',
       anchor-interval '7 days',anchor-interval '1 day' FROM synthetic.run WHERE blocks=0;
INSERT INTO operator_roles(account_id,team_id,granted_at)
SELECT synthetic.key('user',9),synthetic.key('team',1),anchor FROM synthetic.run WHERE blocks=0;
INSERT INTO invitations(id,team_id,created_by,token_digest,expires_at)
SELECT synthetic.key('invite',t),synthetic.key('team',t),synthetic.key('user',n),
       sha256(convert_to('invite-'||t,'UTF8')),anchor+interval '1 hour'
FROM synthetic.member, synthetic.run WHERE pos=1;

-- Sequence number 10 is always the open meeting.
WITH history AS (
    SELECT t,n,k,anchor-(10-k)*interval '12 hours' AS at_time,
           CASE WHEN k=10 THEN 'UNSCHEDULED' WHEN blocks>0 AND k=9 THEN 'CANCELED' ELSE 'COMPLETED' END AS status,
           CASE WHEN blocks=0 THEN 8 ELSE 1 END AS first
    FROM synthetic.member, synthetic.run, generate_series(CASE WHEN blocks=0 THEN 8 ELSE 1 END,10) k WHERE pos=1
)
INSERT INTO meetings(id,team_id,previous_meeting_id,title,status,summary,completed_at,completed_by,created_at,updated_at)
SELECT synthetic.key('meeting',t*10+k),synthetic.key('team',t),
       CASE WHEN k>first THEN synthetic.key('meeting',t*10+k-1) END,'session '||k,status,
       CASE WHEN status='COMPLETED' THEN 'finished' END,
       CASE WHEN status='COMPLETED' THEN at_time END,
       CASE WHEN status='COMPLETED' THEN synthetic.key('user',n) END,at_time-interval '30 minutes',at_time
FROM history;
INSERT INTO preparations(id,team_id,meeting_id,title,assignee_membership_id,due_kind,position)
SELECT synthetic.key('prep',t*100+pos),synthetic.key('team',t),synthetic.key('meeting',t*10+10),
       'prepare '||pos,synthetic.key('member',t*100+pos),'MEETING_START',pos-1
FROM synthetic.member WHERE pos<=30;

-- Compute task identifiers in one pass to avoid a function scan per generated task.
WITH owners AS MATERIALIZED (
    SELECT n,tasks,synthetic.key('user',n) AS owner,seed,blocks,anchor,days
    FROM synthetic.person,synthetic.run
), sample AS (
    SELECT *,anchor-interval '1 second'*
       (CASE WHEN blocks=0 OR k%5<2 THEN (k*7777+n)%604800
             ELSE 604800+(k*7919+n)%((days-7)*86400) END) AS at_time
    FROM owners,generate_series(1,tasks) k
)
INSERT INTO personal_tasks(id,owner_id,title,planned_date,due_at,completed_at,memo,created_at)
SELECT md5(seed||':task:'||n||':'||k)::uuid,owner,'plan '||k,
       CASE WHEN blocks>0 AND ((k-1)%20 BETWEEN 10 AND 15 OR (k-1)%20>=18)
            THEN (anchor AT TIME ZONE 'Asia/Seoul')::date - (k%10) END,
       CASE WHEN blocks>0 AND (k-1)%20>=16 THEN anchor-(k%10)*interval '1 day' END,
       CASE WHEN blocks>0 AND k%2=1 THEN at_time END, repeat('x',80),at_time
FROM sample;

INSERT INTO personal_events(id,owner_id,title,starts_at)
SELECT synthetic.key('event',n*10+k),synthetic.key('user',n),'event '||k,anchor+k*interval '1 hour'
FROM synthetic.person,synthetic.run,generate_series(1,4) k WHERE blocks>0;
INSERT INTO routine_templates(id,owner_id,title,items)
SELECT synthetic.key('template',n),synthetic.key('user',n),'template',
       jsonb_build_array(jsonb_build_object('id',synthetic.key('item',n),'title','exercise',
                                            'repeat','DAILY','startsLocalTime',null,'quantity',null))
FROM synthetic.person,synthetic.run WHERE blocks>0;
INSERT INTO friendships(id,sender,recipient,created_at,accepted_at)
SELECT synthetic.key('friend',n),synthetic.key('user',n),synthetic.key('user',n+200),
       anchor-interval '8 days',anchor-interval '7 days'
FROM synthetic.person,synthetic.run WHERE blocks>0 AND (n-1)%1000<200;
INSERT INTO file_assets(id,root_id,version,owner_id,kind,name,content_type,content,size,created_at)
SELECT synthetic.key('file',n),synthetic.key('file',n),1,synthetic.key('user',n),'ATTACHMENT',
       'sample.txt','text/plain',convert_to(repeat('x',len),'UTF8'),len,anchor-interval '1 day'
FROM (SELECT n, CASE WHEN (n-1)%1000<80 THEN 1024 WHEN (n-1)%1000<98 THEN 65536 ELSE 1048576 END len
      FROM synthetic.person WHERE (n-1)%1000<100) s,synthetic.run WHERE blocks>0;

-- Let real inbox triggers handle history before any synthetic subscription is active.
INSERT INTO team_chat_messages(id,team_id,author_membership_id,body,created_at)
SELECT synthetic.key('message',t*1000+k),synthetic.key('team',t),synthetic.key('member',t*100+1),
       'history '||k,anchor-interval '1 day'*
       CASE WHEN k<=120 THEN 7+(120-k)*(days-7)/120.0 ELSE (201-k)*7/80.0 END
FROM synthetic.member,synthetic.run,generate_series(1,200) k WHERE pos=1 AND blocks>0 ORDER BY t,k;
UPDATE interaction_inbox i SET happened_at=m.created_at
FROM team_chat_messages m WHERE m.id=i.event_id AND i.kind='TEAM';

INSERT INTO push_subscriptions(id,account_id,endpoint,endpoint_digest,p256dh,auth,registered_session_id,updated_at)
SELECT synthetic.key('device',n*10+d),synthetic.key('user',n),'https://synthetic.invalid/'||n||'/'||d,
       sha256(convert_to('https://synthetic.invalid/'||n||'/'||d,'UTF8')),'synthetic','synthetic',
       synthetic.key('browser',n*10+d),anchor
FROM synthetic.person,synthetic.run,generate_series(1,devices) d;
