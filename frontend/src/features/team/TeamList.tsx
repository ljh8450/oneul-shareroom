import { MobileIcon } from '../../MobileIcon';
import { CommunityEntry } from '../community/CommunityEntry';
import { useCallback, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { createTeam, listTeams, type Team } from './teamApi';
import { teamErrorMessage } from '../../shared/api/http';
import { navigateTo, teamPath } from '../../teamEntry';
import { usePageQuery, useTeamAction } from '../../shared/api/useTeamRequests';
import { TeamDirectory } from './TeamDirectory';
import { useRemember } from '../../recentSummary';

export function TeamList({ accountId, active, checkSession, memory, takeTeams }: {
  takeTeams: (id: string) => {items: Team[]} | undefined;
  accountId: string;
  active: boolean;
  checkSession: () => void;
  memory?: { search: string; page: number };
}) {
  const read = useCallback(async (signal: AbortSignal) => takeTeams(accountId) ?? listTeams(signal), [accountId, takeTeams]);
  const { result, reload } = usePageQuery(read, active, checkSession);
  const action = useTeamAction(checkSession);
  const items = result.kind === 'ready' ? result.data.items : undefined;
  useRemember('list', items, action.busy || action.error || result.kind === 'error' ? null : active ? items?.length : undefined,
    items?.filter(team => team.role === 'LEADER').length);
  const [creating, setCreating] = useState(false);
  const [name, setName] = useState('');
  const [validation, setValidation] = useState('');
  const request = useRef<{ name: string; key: string } | null>(null);
  const createButton = useRef<HTMLButtonElement>(null);
  const nameField = useRef<HTMLInputElement>(null);

  function submit(event: FormEvent) {
    event.preventDefault();
    const trimmed = name.trim();
    if (!trimmed || Array.from(trimmed).length > 80) {
      setValidation('팀 이름을 1자 이상 80자 이하로 입력해 주세요.');
      nameField.current?.focus();
      return;
    }
    setValidation('');
    if (request.current?.name !== trimmed) request.current = { name: trimmed, key: crypto.randomUUID() };
    const { key } = request.current;
    void action.run(async signal => {
      const team = await createTeam(accountId, trimmed, key, signal);
      if (!signal.aborted) navigateTo(teamPath(team.id));
    });
  }

  return (
    <>
      <div className="team-page-heading directory-heading">
        <h1>내 팀</h1>
        {active && <CommunityEntry from="teams" {...{accountId, checkSession}} refresh={reload}/>}
        {!creating && <button className="team-primary" type="button" ref={createButton}
          onClick={() => setCreating(true)}><MobileIcon name="plus" />팀 만들기</button>}
      </div>
      {creating && (
        <section className="team-card team-create" aria-labelledby="team-create-title">
          <h2 id="team-create-title">새 팀 만들기</h2>
          <form onSubmit={submit}>
            <label htmlFor="team-name">팀 이름</label>
            <input ref={nameField} id="team-name" name="name" value={name} maxLength={160} autoFocus
              placeholder="예를 들어 데이터베이스 스터디" autoComplete="off"
              aria-invalid={Boolean(validation)} aria-describedby={validation ? 'team-name-error' : undefined}
              disabled={action.busy} onChange={event => {
                setName(event.target.value);
                setValidation('');
                action.setError(null);
              }} />
            {validation && <p className="team-message team-error" role="alert" id="team-name-error">{validation}</p>}
            {action.error != null && <p className="team-message team-error" role="alert">{teamErrorMessage(action.error)}</p>}
            <div className="team-actions">
              <button className="team-primary" type="submit" disabled={action.busy}>
                {action.busy ? '팀을 만들고 있어요' : '팀 생성'}
              </button>
              <button className="team-secondary" type="button" disabled={action.busy} onClick={() => {
                setCreating(false);
                requestAnimationFrame(() => createButton.current?.focus());
              }}>닫기</button>
            </div>
          </form>
        </section>
      )}
      <section className="team-card joined-directory" aria-labelledby="joined-teams">
        <h2 id="joined-teams">참여 중인 팀
          {result.kind === 'ready' && <span className="directory-count">{result.data.items.length}</span>}
        </h2>
        {result.kind === 'loading' && <p role="status">팀 목록을 불러오고 있어요.</p>}
        {result.kind === 'error' && (
          <>
            <p className="team-error" role="alert">팀 목록을 불러오지 못했어요. {teamErrorMessage(result.error)}</p>
            <button className="team-secondary" type="button" onClick={reload}>다시 시도</button>
          </>
        )}
        {result.kind === 'ready' && (result.data.items.length ? (
          <TeamDirectory label="팀" items={result.data.items} name={team => team.name}
            role={team => team.role === 'LEADER' ? '팀장' : '멤버'} memory={memory}>
            {team => (
              <li key={team.id}>
                <a className="team-row team-row-link" href={teamPath(team.id)}>
                  <span className="team-initial" aria-hidden="true">{team.name.match(/[\p{L}\p{N}]/u)?.[0] ?? <MobileIcon name="team" />}</span><strong>{team.name}</strong>
                  <span className="team-role" data-leader={team.role === 'LEADER' || undefined}>{team.role === 'LEADER' ? '팀장' : '멤버'}</span>
                  <span className="team-row-arrow" aria-hidden="true">›</span>
                </a>
              </li>
            )}
          </TeamDirectory>
        ) : <div className="directory-empty">
          <MobileIcon name="team" />
          <strong>아직 참여 중인 팀이 없어요.</strong>
          <p>초대를 받았다면 초대 링크를 열어 참여하세요.</p>
        </div>)}
      </section>
    </>
  );
}
